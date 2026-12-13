package team

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// 与团队版、Java 客户端同一组黄金值(协议 3.2)
func TestBucketIndex(t *testing.T) {
	cases := map[int64]int{-1: 0, 0: 0, 63: 63, 64: 64, 127: 127, 128: 128, 129: 128, 1000: 317, 1_000_000: 954,
		4_294_967_295: 1727, 1 << 62: 1727}
	for v, want := range cases {
		if got := bucketIndex(v); got != want {
			t.Errorf("bucketIndex(%d) = %d, want %d", v, got, want)
		}
	}
}

func TestNormalizeRoute(t *testing.T) {
	cases := map[string]string{
		"/orders/:id":         "/orders/{id}",
		"/files/*path":        "/files/{path}",
		"/a/*":                "/a/{*}",
		"/a/+":                "/a/{*}",
		"/u/:id?":             "/u/{id}",
		"/f/:name.:ext":       "/f/{name}.{ext}",
		"/u/{id:[0-9]{2,}}/x": "/u/{id}/x",
		"/files/{path...}":    "/files/{path}",
		"/exact/{$}":          "/exact/",
		"/v1/items:batch":     "/v1/items:batch",
		"/plain":              "/plain",
		"/中文/:名":              "/中文/{名}",
	}
	for in, want := range cases {
		if got := normalizeRoute(in); got != want {
			t.Errorf("normalizeRoute(%q) = %q, want %q", in, got, want)
		}
	}
}

type clock struct{ ms atomic.Int64 }

func (c *clock) now() time.Time          { return time.UnixMilli(c.ms.Load()) }
func (c *clock) advance(d time.Duration) { c.ms.Add(d.Milliseconds()) }

func testMetrics() (*Metrics, *clock) {
	c := &clock{}
	c.ms.Store(600_000_000)
	return newMetrics(c.now), c
}

func TestAggregatePerEndpointAndMinute(t *testing.T) {
	m, c := testMetrics()
	m.Observe("GET", "/orders/:id", 200, 10*time.Millisecond)
	m.Observe("GET", "/orders/:id", 404, 10*time.Millisecond)
	m.Observe("GET", "/orders/:id", 503, time.Second)
	m.Observe("GET", "", 200, time.Second)
	m.Observe("GET", "/csap/apidoc", 200, time.Second)
	m.sealClosed(false)
	if b, _ := m.peek(); len(b) != 0 {
		t.Fatalf("当前分钟还没结束: %v", b)
	}
	c.advance(time.Minute)
	m.sealClosed(false)
	b, _ := m.peek()
	if len(b) != 1 {
		t.Fatalf("batch = %d", len(b))
	}
	data, _ := json.Marshal(b[0])
	want := `{"method":"GET","path":"/orders/{id}","count":3,"s4xx":1,"s5xx":1,"sumMicros":1020000,"maxMicros":1000000,` +
		`"hist":[[` + strconv.Itoa(bucketIndex(10_000)) + `,2],[` + strconv.Itoa(bucketIndex(1_000_000)) + `,1]]}`
	if string(data) != want || b[0].minute != 600_000_000 {
		t.Errorf("got %s @%d\nwant %s", data, b[0].minute, want)
	}
}

func TestMetricsAreBounded(t *testing.T) {
	m, c := testMetrics()
	for i := range maxSeries + 20 {
		m.Observe("GET", "/p"+strconv.Itoa(i), 200, time.Millisecond)
	}
	m.sealClosed(true)
	if len(m.pending) != maxSeries+1 || m.other.cur.Count != 0 {
		t.Fatalf("pending = %d", len(m.pending))
	}
	for range 12 {
		c.advance(time.Minute)
		for i := range maxSeries {
			m.Observe("GET", "/p"+strconv.Itoa(i), 200, time.Millisecond)
		}
	}
	m.sealClosed(true)
	if len(m.pending) != maxPending || m.dropped == 0 {
		t.Errorf("pending = %d dropped = %d", len(m.pending), m.dropped)
	}
	m.clearPending()
	for range maxMinutes + 5 {
		m.Observe("GET", "/p0", 200, time.Millisecond)
		c.advance(time.Minute)
	}
	m.sealClosed(false)
	if len(m.pending) != maxMinutes || m.dropped != 5 {
		t.Errorf("pending = %d dropped = %d", len(m.pending), m.dropped)
	}
}

func TestConcurrentObserveLosesNothing(t *testing.T) {
	m := newMetrics(time.Now)
	var wg sync.WaitGroup
	for g := range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range 2000 {
				m.Observe("GET", "/p"+strconv.Itoa((g+i)%5), 200, time.Millisecond)
				if i%500 == 0 {
					m.sealClosed(true)
				}
			}
		}()
	}
	wg.Wait()
	m.sealClosed(true)
	total := m.dropped
	for _, w := range m.pending {
		total += w.Count
	}
	if total != 16000 {
		t.Errorf("total = %d", total)
	}
}

type metricsServer struct {
	*httptest.Server
	mu     sync.Mutex
	status int
	paths  []string
	bodies []string
}

func newMetricsServer() *metricsServer {
	s := &metricsServer{status: 200}
	s.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		s.mu.Lock()
		defer s.mu.Unlock()
		s.paths = append(s.paths, r.URL.Path)
		if r.URL.Path == metricsPath {
			s.bodies = append(s.bodies, string(b))
			w.WriteHeader(s.status)
		}
		_, _ = io.WriteString(w, `{}`)
	}))
	return s
}

func (s *metricsServer) set(status int) { s.mu.Lock(); s.status = status; s.mu.Unlock() }
func (s *metricsServer) sent() int      { s.mu.Lock(); defer s.mu.Unlock(); return len(s.bodies) }

func testReporter(url string) (*reporter, *Metrics, *clock) {
	m, c := testMetrics()
	r := &Registration{url: url, token: "secret", log: slog.New(slog.NewTextHandler(io.Discard, nil)), cli: &http.Client{},
		tm: timing{second: time.Second, timeout: time.Second}, reg: registerRequest{Service: "svc", InstanceID: "h:1"}}
	return newReporter(r, m), m, c
}

func TestReporterHandlesResponses(t *testing.T) {
	srv := newMetricsServer()
	defer srv.Close()
	p, m, c := testReporter(srv.URL)
	one := func() {
		m.Observe("GET", "/a", 500, 2*time.Millisecond)
		c.advance(time.Minute)
	}
	ctx := context.Background()

	one()
	for _, code := range []int{500, 409, 429} {
		srv.set(code)
		p.flush(ctx)
		if len(m.pending) != 1 {
			t.Fatalf("HTTP %d 应保留数据", code)
		}
	}
	srv.set(200)
	p.flush(ctx)
	if len(m.pending) != 0 {
		t.Fatal("发送成功应移出")
	}
	body := srv.bodies[len(srv.bodies)-1]
	for _, want := range []string{`"service":"svc"`, `"instanceId":"h:1"`, `"bootId":"` + p.bootID + `"`, `"minute":600000000`,
		`"endpoints":[{"method":"GET","path":"/a","count":1,"s4xx":0,"s5xx":1,"sumMicros":2000,"maxMicros":2000`} {
		if !strings.Contains(body, want) {
			t.Errorf("请求体缺少 %s: %s", want, body)
		}
	}

	one()
	srv.set(400)
	p.flush(ctx)
	if len(m.pending) != 0 {
		t.Error("400 重发也不会成功,应丢弃")
	}
	one()
	srv.set(401)
	n := srv.sent()
	p.flush(ctx)
	p.flush(ctx)
	if len(m.pending) != 1 || srv.sent() != n+1 {
		t.Error("401 应保留数据并暂停发送")
	}
	p.pausedUntil = time.Time{}
	srv.set(404)
	p.flush(ctx)
	if len(m.pending) != 0 || p.pausedUntil.Before(time.Now().Add(9*time.Minute)) {
		t.Error("404(旧团队版)应丢弃并长时间暂停")
	}
}

func TestMetricsDisabledByDefaultAndCloseFlushesBeforeDeregister(t *testing.T) {
	srv := newMetricsServer()
	defer srv.Close()
	off := Register(context.Background(), Options{URL: srv.URL, Token: "t", BaseURL: "http://127.0.0.1:1", Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	if off.Metrics() != nil {
		t.Error("默认应关闭")
	}
	off.Metrics().Observe("GET", "/a", 200, 0) // nil 安全
	off.Close()
	var none *Registration
	if none.Metrics() != nil || (&Registration{}).Metrics() != nil {
		t.Error("零值应返回 nil")
	}

	reg := Register(context.Background(), Options{URL: srv.URL, Token: "t", BaseURL: "http://127.0.0.1:1", Metrics: true, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	reg.Metrics().Observe("GET", "/a", 200, time.Millisecond)
	time.Sleep(200 * time.Millisecond) // 等首次注册完成
	srv.mu.Lock()
	srv.paths = nil
	srv.mu.Unlock()
	reg.Close()
	srv.mu.Lock()
	defer srv.mu.Unlock()
	if len(srv.paths) != 2 || srv.paths[0] != metricsPath || srv.paths[1] != deregisterPath {
		t.Errorf("关闭时应先补发监控再注销: %v", srv.paths)
	}
}

func TestMetricsUnreachableServerDoesNotBlock(t *testing.T) {
	start := time.Now()
	reg := Register(context.Background(), Options{URL: "http://127.0.0.1:1", Token: "t", BaseURL: "http://127.0.0.1:2", Metrics: true, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))})
	for range 1000 {
		reg.Metrics().Observe("GET", "/a", 200, time.Millisecond)
	}
	reg.Close()
	if d := time.Since(start); d > 5*time.Second {
		t.Errorf("耗时 %v", d)
	}
}

func BenchmarkObserve(b *testing.B) {
	m := newMetrics(time.Now)
	b.ReportAllocs()
	for range b.N {
		start := time.Now()
		m.Observe("GET", "/orders/:id", 200, time.Since(start))
	}
}

func BenchmarkObserveParallel(b *testing.B) {
	m := newMetrics(time.Now)
	b.ReportAllocs()
	b.RunParallel(func(pb *testing.PB) {
		for pb.Next() {
			start := time.Now()
			m.Observe("GET", "/orders/:id", 200, time.Since(start))
		}
	})
}

// 基线:只取两次时间,用来从上面的结果里扣掉
func BenchmarkObserveBaseline(b *testing.B) {
	var sink time.Duration
	for range b.N {
		start := time.Now()
		sink += time.Since(start)
	}
	_ = sink
}
