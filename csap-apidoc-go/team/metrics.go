package team

// 接口监控:按接口、按分钟累计调用次数、错误数和耗时直方图,每分钟上报团队版
// (协议见仓库 docs/design/team-integration.md 第 3 节,与 Java 客户端一致)。只记次数和耗时,不接触参数和内容。

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"math/bits"
	mrand "math/rand/v2"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	metricsPath = "/api/open/v1/metrics"

	histBuckets  = 1728
	histMaxValue = 1<<32 - 1

	maxSeries        = 500
	maxMinutes       = 60
	maxPending       = 5000
	maxRouteLen      = 256
	batchMinutes     = 10
	batchRecords     = 2000
	closeTimeout     = 2 * time.Second
	authPause        = 300 * time.Second
	unsupportedPause = 600 * time.Second
	minuteMillis     = int64(60_000)

	otherMethod = "*"
	otherPath   = "(other)"
)

// bucketIndex 把微秒耗时映射到桶号:每个 2 的幂区间均分 64 份。
func bucketIndex(micros int64) int {
	v := uint64(0)
	if micros > 0 {
		v = min(uint64(micros), histMaxValue)
	}
	if v < 64 {
		return int(v)
	}
	shift := bits.Len64(v) - 1 - 6
	return shift*64 + int(v>>shift)
}

// Metrics 收集并上报接口监控数据,由 Register 在 Options.Metrics 为 true 时创建,用 Registration.Metrics 取得。
// nil 可以安全调用(什么都不做),适配器的中间件拿到 nil 时直接放行。
//
// 内存有上限,与流量无关:最多 500 个接口(超出的合并记为 "* (other)"),
// 待发送最多 60 分钟且不超过 5000 条记录,超出丢最旧的。
type Metrics struct {
	now    func() time.Time
	series atomic.Pointer[map[seriesKey]*series] // 只读快照,新增接口时复制
	mu     sync.Mutex                            // 保护 series 的写入
	other  series

	pmu     sync.Mutex // 保护下面三项
	pending []*window
	newest  int64
	dropped int64
}

type seriesKey struct{ method, route string }

type series struct {
	mu           sync.Mutex
	method, path string
	cur          window
	buckets      [histBuckets]uint32
	low, high    int
}

// window 是一个接口在一个分钟里的数据;字段顺序与协议一致。
type window struct {
	Method    string     `json:"method"`
	Path      string     `json:"path"`
	Count     int64      `json:"count"`
	S4xx      int64      `json:"s4xx"`
	S5xx      int64      `json:"s5xx"`
	SumMicros int64      `json:"sumMicros"`
	MaxMicros int64      `json:"maxMicros"`
	Hist      [][2]int64 `json:"hist"`
	minute    int64
}

func newMetrics(now func() time.Time) *Metrics {
	m := &Metrics{now: now, other: series{method: otherMethod, path: otherPath, low: histBuckets, high: -1}}
	m.series.Store(&map[seriesKey]*series{})
	return m
}

// Observe 记录一个完成的请求。route 是框架匹配到的路由模式(如 /orders/:id 或 /orders/{id}),
// 为空(没匹配到路由)不记。供适配器和自定义框架调用;nil 接收者什么都不做。
func (m *Metrics) Observe(method, route string, status int, d time.Duration) {
	if m == nil || route == "" {
		return
	}
	s := (*m.series.Load())[seriesKey{method, route}]
	if s == nil {
		if s = m.addSeries(method, route); s == nil {
			return
		}
	}
	micros := max(d.Microseconds(), 0)
	b := bucketIndex(micros)
	s.mu.Lock()
	defer s.mu.Unlock()
	minute := m.now().UnixMilli() / minuteMillis * minuteMillis
	if minute > s.cur.minute {
		m.seal(s)
		s.cur.minute = minute
	}
	s.cur.Count++
	switch {
	case status >= 500:
		s.cur.S5xx++
	case status >= 400:
		s.cur.S4xx++
	}
	s.cur.SumMicros += micros
	s.cur.MaxMicros = max(s.cur.MaxMicros, micros)
	s.buckets[b]++
	s.low = min(s.low, b)
	s.high = max(s.high, b)
}

// addSeries 为新接口建立累计项;文档框架自己的接口返回 nil。
func (m *Metrics) addSeries(method, route string) *series {
	path := normalizeRoute(route)
	if excludedRoute(path) {
		return nil
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	old := *m.series.Load()
	key := seriesKey{method, route}
	if s := old[key]; s != nil {
		return s
	}
	if len(old) >= maxSeries {
		return &m.other
	}
	// fiber 的字符串指向请求缓冲区,存下来之前要复制
	key = seriesKey{strings.Clone(method), strings.Clone(route)}
	s := &series{method: key.method, path: strings.Clone(path), low: histBuckets, high: -1}
	next := make(map[seriesKey]*series, len(old)+1)
	for k, v := range old {
		next[k] = v
	}
	next[key] = s
	m.series.Store(&next)
	return s
}

// excludedRoute:文档框架自己的接口不统计。
func excludedRoute(p string) bool {
	return p == "/favicon.ico" || p == "/csap-api.html" || strings.HasPrefix(p, "/csap/") ||
		strings.HasPrefix(p, "/csap-ui/") || strings.HasPrefix(p, "/devtools")
}

// normalizeRoute 把各框架的路由写法统一成 {name}:gin / echo / fiber 的 :id、*path、*、+,
// chi 的 {id:正则},ServeMux 的 {id...}、{$}。
func normalizeRoute(route string) string {
	if !strings.ContainsAny(route, ":*+{") {
		return clip(route)
	}
	var b strings.Builder
	for i := 0; i < len(route); {
		c := route[i]
		switch {
		case c == '{': // 到匹配的 } 为止(正则里可能有嵌套的 {})
			depth, j := 1, i+1
			for ; j < len(route) && depth > 0; j++ {
				switch route[j] {
				case '{':
					depth++
				case '}':
					depth--
				}
			}
			end := j
			if depth == 0 {
				end = j - 1
			}
			name, _, _ := strings.Cut(route[i+1:end], ":")
			name = strings.TrimSuffix(name, "...")
			if name != "$" {
				b.WriteString("{" + name + "}")
			}
			i = j
		case c == ':' && i > 0 && (route[i-1] == '/' || route[i-1] == '-' || route[i-1] == '.'):
			j := i + 1
			for j < len(route) && !strings.ContainsRune("/-.", rune(route[j])) {
				j++
			}
			b.WriteString("{" + strings.TrimSuffix(route[i+1:j], "?") + "}")
			i = j
		case c == '*' || c == '+':
			j := i + 1
			for j < len(route) && route[j] != '/' {
				j++
			}
			name := route[i+1 : j]
			if name == "" {
				name = "*"
			}
			b.WriteString("{" + name + "}")
			i = j
		default:
			b.WriteByte(c)
			i++
		}
	}
	return clip(b.String())
}

func clip(s string) string {
	if len(s) > maxRouteLen {
		return strings.ToValidUTF8(s[:maxRouteLen], "")
	}
	return s
}

// seal 把一个接口当前窗口的数据移到待发送队列;调用方持有 s.mu。
func (m *Metrics) seal(s *series) {
	if s.cur.Count == 0 {
		return
	}
	w := s.cur
	w.Method, w.Path = s.method, s.path
	for i := s.low; i <= s.high; i++ {
		if n := s.buckets[i]; n > 0 {
			w.Hist = append(w.Hist, [2]int64{int64(i), int64(n)})
			s.buckets[i] = 0
		}
	}
	s.low, s.high = histBuckets, -1
	s.cur = window{minute: w.minute}

	m.pmu.Lock()
	defer m.pmu.Unlock()
	m.pending = append(m.pending, &w)
	m.newest = max(m.newest, w.minute)
	for len(m.pending) > maxPending || (len(m.pending) > 0 && m.pending[0].minute <= m.newest-maxMinutes*minuteMillis) {
		m.dropped += m.pending[0].Count
		m.pending[0] = nil
		m.pending = m.pending[1:]
	}
}

// sealClosed 把已经结束的分钟封口;all 为 true 时连当前未满的分钟一起(只在关闭时用)。
func (m *Metrics) sealClosed(all bool) {
	current := m.now().UnixMilli() / minuteMillis * minuteMillis
	sealIf := func(s *series) {
		s.mu.Lock()
		defer s.mu.Unlock()
		if all || s.cur.minute < current {
			m.seal(s)
		}
	}
	for _, s := range *m.series.Load() {
		sealIf(s)
	}
	sealIf(&m.other)
}

// peek 返回最旧的一批记录,不移出队列。
func (m *Metrics) peek() (batch []*window, dropped int64) {
	m.pmu.Lock()
	defer m.pmu.Unlock()
	minutes := map[int64]bool{}
	for _, w := range m.pending {
		if len(batch) >= batchRecords || (!minutes[w.minute] && len(minutes) >= batchMinutes) {
			break
		}
		minutes[w.minute] = true
		batch = append(batch, w)
	}
	return batch, m.dropped
}

// remove 移出已处理的记录,并扣掉已经上报过的丢弃数。
func (m *Metrics) remove(sent []*window, dropped int64) {
	set := make(map[*window]bool, len(sent))
	for _, w := range sent {
		set[w] = true
	}
	m.pmu.Lock()
	defer m.pmu.Unlock()
	kept := m.pending[:0]
	for _, w := range m.pending {
		if !set[w] {
			kept = append(kept, w)
		}
	}
	clear(m.pending[len(kept):])
	m.pending = kept
	m.dropped = max(m.dropped-dropped, 0)
}

func (m *Metrics) clearPending() {
	m.pmu.Lock()
	defer m.pmu.Unlock()
	m.pending, m.dropped = nil, 0
}

// ---- 上报 ----

type metricsWindow struct {
	Minute    int64     `json:"minute"`
	Endpoints []*window `json:"endpoints"`
}

type metricsRequest struct {
	Service    string          `json:"service"`
	InstanceID string          `json:"instanceId"`
	BootID     string          `json:"bootId"`
	Dropped    int64           `json:"dropped"`
	Windows    []metricsWindow `json:"windows"`
}

// reporter 持有上报状态;只在一个 goroutine 里使用(Close 在它退出之后再用)。
type reporter struct {
	r           *Registration
	m           *Metrics
	bootID      string
	pausedUntil time.Time
	failures    int
	warned      bool // 已经为 401/403/404 打过日志
	done        chan struct{}
}

func newReporter(r *Registration, m *Metrics) *reporter {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return &reporter{r: r, m: m, bootID: hex.EncodeToString(b), done: make(chan struct{})}
}

// loop 每分钟第 2–10 秒发送一次。
func (p *reporter) loop(ctx context.Context) {
	defer close(p.done)
	defer func() {
		if e := recover(); e != nil {
			p.r.log.Error("csap-apidoc 监控上报协程异常退出")
		}
	}()
	offset := 2*time.Second + mrand.N(8*time.Second)
	for {
		now := time.Now()
		t := time.NewTimer(now.Truncate(time.Minute).Add(time.Minute + offset).Sub(now))
		select {
		case <-ctx.Done():
			t.Stop()
			return
		case <-t.C:
		}
		p.flush(ctx)
	}
}

// flush 发送已封口的窗口,直到发完、遇到失败或 ctx 结束。
func (p *reporter) flush(ctx context.Context) {
	p.m.sealClosed(false)
	p.send(ctx)
}

func (p *reporter) send(ctx context.Context) {
	for ctx.Err() == nil && !time.Now().Before(p.pausedUntil) {
		batch, dropped := p.m.peek()
		if len(batch) == 0 || !p.post(ctx, batch, dropped) {
			return
		}
	}
}

// post 发一批;返回是否可以继续发下一批。
func (p *reporter) post(ctx context.Context, batch []*window, dropped int64) bool {
	req := metricsRequest{Service: p.r.reg.Service, InstanceID: p.r.reg.InstanceID, BootID: p.bootID, Dropped: dropped}
	at := map[int64]int{}
	for _, w := range batch {
		i, ok := at[w.minute]
		if !ok {
			i = len(req.Windows)
			at[w.minute] = i
			req.Windows = append(req.Windows, metricsWindow{Minute: w.minute})
		}
		req.Windows[i].Endpoints = append(req.Windows[i].Endpoints, w)
	}
	ctx, cancel := context.WithTimeout(ctx, p.r.tm.timeout)
	defer cancel()
	_, err := p.r.post(ctx, metricsPath, req)
	log := p.r.log
	if err == nil {
		p.m.remove(batch, dropped)
		if p.failures > 0 || p.warned {
			log.Info("csap-apidoc 监控上报已恢复")
		}
		p.failures, p.warned = 0, false
		return true
	}
	status := 0
	if se, ok := err.(*statusError); ok {
		status = se.status
	}
	switch {
	case status == http.StatusUnauthorized || status == http.StatusForbidden:
		p.pausedUntil = time.Now().Add(authPause)
		if !p.warned {
			p.warned = true
			log.Warn("csap-apidoc 监控上报被拒绝:令牌无效或权限不足,之后每 300 秒重试一次", "status", status)
		}
		return false
	case status == http.StatusNotFound:
		p.pausedUntil = time.Now().Add(unsupportedPause)
		p.m.clearPending()
		if !p.warned {
			p.warned = true
			log.Warn("csap-apidoc 团队版不支持接口监控(需要 1.6 及以上),监控数据丢弃")
		}
		return false
	case status >= 400 && status < 500 && status != http.StatusRequestTimeout && status != http.StatusConflict &&
		status != http.StatusTooManyRequests:
		p.m.remove(batch, 0) // 重发也不会成功
	}
	p.failures++
	if p.failures == 1 || p.failures%warnEvery == 0 {
		log.Warn("csap-apidoc 监控上报失败", "consecutiveFailures", p.failures, "error", p.r.scrub(err.Error()))
	}
	return false
}

// close 把剩下的数据(含当前未满的分钟)补发一次,总共最多 2 秒。要在 loop 退出后调用。
func (p *reporter) close() {
	ctx, cancel := context.WithTimeout(context.Background(), closeTimeout)
	defer cancel()
	p.m.sealClosed(true)
	p.send(ctx)
}
