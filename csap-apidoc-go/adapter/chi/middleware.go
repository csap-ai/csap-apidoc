package chi

import (
	"bufio"
	"bytes"
	"log/slog"
	"mime"
	"net"
	"net/http"
	"strings"

	"github.com/go-chi/chi/v5"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/filter"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// match 是一次请求命中的接口路由。
type match struct {
	route  string // 文档里登记的写法
	params *chi.Context
}

// resolve 找出请求命中的接口。chi 的 Use 中间件在路由匹配之前执行,这时拿不到路由路径,
// 所以还没匹配完时按根路由树查一次;已经匹配完(With、或 handler 写响应时)直接用结果。
func resolve(doc *apidoc.Doc, r *http.Request) (*apidoc.Endpoint, match) {
	rctx := chi.RouteContext(r.Context())
	if rctx == nil {
		return nil, match{}
	}
	snap := doc.Snapshot()
	lookup := func(p string, params *chi.Context) (*apidoc.Endpoint, match) {
		p = docRoute(p)
		trimmed := strings.TrimSuffix(p, "/")
		for _, c := range [...]string{p, trimmed, trimmed + "/"} {
			ep := snap.Endpoint(r.Method, c)
			if ep == nil && r.Method == http.MethodHead {
				ep = snap.Endpoint(http.MethodGet, c)
			}
			if ep != nil {
				return ep, match{route: c, params: params}
			}
		}
		return nil, match{}
	}
	// 子路由里还没匹配完时,RoutePattern 以 * 结尾
	if p := rctx.RoutePattern(); p != "" && !strings.HasSuffix(p, "*") {
		if ep, m := lookup(p, rctx); ep != nil {
			return ep, m
		}
	}
	if rctx.Routes == nil {
		return nil, match{}
	}
	path := r.URL.RawPath
	if path == "" {
		path = r.URL.Path
	}
	// 前面的中间件(如 StripSlashes)改写了路径时用改写后的
	if len(rctx.RoutePatterns) == 0 && rctx.RoutePath != "" {
		path = rctx.RoutePath
	}
	tries := []string{path}
	if len(path) > 1 && strings.HasSuffix(path, "/") { // StripSlashes 排在本中间件之后
		tries = append(tries, strings.TrimSuffix(path, "/"))
	}
	for _, try := range tries {
		tctx := chi.NewRouteContext()
		if p := rctx.Routes.Find(tctx, r.Method, try); p != "" {
			return lookup(p, tctx)
		}
	}
	return nil, match{}
}

// ResponseFilter 返回字段过滤中间件:接口配置了返回规则时,按白名单裁剪 JSON 返回,
// 代码里返回了、但规则没放行的字段不输出。没有规则的接口不受影响,也不缓冲。规则热更新后下一个请求即生效。
//
//	r.Use(chiadapter.ResponseFilter(doc))
//
// 默认只裁剪 2xx 响应,4xx/5xx 的错误体原样输出;可用 apidoc.Options.ShouldFilter 自定义(再按响应体细判用 ShouldFilterBody),
// 用 apidoc.Options.FilterEndpoints 按接口关闭。r.Use 和 With 都可以用。
func ResponseFilter(doc *apidoc.Doc) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			// 要不要过滤到第一次写响应时再定:那时 chi 已经完成匹配,不受改写路径的中间件影响
			fw := &filterWriter{ResponseWriter: w, doc: doc, r: r, status: http.StatusOK}
			next.ServeHTTP(fw, r)
			fw.finish()
		})
	}
}

// RequestValidator 请求参数校验中间件,模式(关闭 / 观察 / 拦截)见 validate.Options。
// r.Use 和 With 都可以用。
func RequestValidator(v *validate.Validator) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ep, m := resolve(v.Doc(), r)
			if ep == nil {
				next.ServeHTTP(w, r)
				return
			}
			param := func(name string) string {
				if s := m.params.URLParam(name); s != "" || name != "path" {
					return s
				}
				return m.params.URLParam("*")
			}
			if v.Handle(w, r, m.route, param) {
				next.ServeHTTP(w, r)
			}
		})
	}
}

// filterWriter 在第一次写响应时决定要不要过滤:要过滤就缓冲,结束后统一裁剪再写出,否则直接透传。
type filterWriter struct {
	http.ResponseWriter
	doc         *apidoc.Doc
	r           *http.Request
	decided     bool
	mask        *filter.Node // 非 nil 表示缓冲中
	buf         bytes.Buffer
	status      int
	wroteHeader bool
}

func (w *filterWriter) decide() {
	if w.decided {
		return
	}
	w.decided = true
	if ep, _ := resolve(w.doc, w.r); ep != nil {
		w.mask = ep.ResponseMask
	}
}

func (w *filterWriter) WriteHeader(code int) {
	w.decide()
	if w.mask == nil {
		w.ResponseWriter.WriteHeader(code)
		return
	}
	if !w.wroteHeader {
		w.status = code
		w.wroteHeader = true
	}
}

func (w *filterWriter) Write(b []byte) (int, error) {
	w.decide()
	if w.mask == nil {
		return w.ResponseWriter.Write(b)
	}
	w.wroteHeader = true
	return w.buf.Write(b)
}

// Flush 在缓冲模式下不做事:流式输出(SSE 等)的接口不应该配置返回过滤。
func (w *filterWriter) Flush() {
	w.decide()
	if w.mask == nil {
		_ = http.NewResponseController(w.ResponseWriter).Flush()
	}
}

// Hijack 让 WebSocket 等库的 w.(http.Hijacker) 断言照常可用:根路由 Use 时所有接口都经过本类型。
func (w *filterWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	return http.NewResponseController(w.ResponseWriter).Hijack()
}

// Unwrap 供 http.ResponseController 使用(超时设置等)。
func (w *filterWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// finish 在 handler 返回后写出缓冲的响应。
func (w *filterWriter) finish() {
	w.decide()
	if w.mask == nil {
		return
	}
	out := w.buf.Bytes()
	mask := w.mask
	if !w.doc.ShouldFilter(w.r, w.status) || !w.doc.ShouldFilterBody(w.r, w.status, out) {
		mask = nil
	}
	if mask != nil {
		ct, _, _ := mime.ParseMediaType(w.Header().Get("Content-Type"))
		if ct == "" && len(out) > 0 {
			ct, _, _ = mime.ParseMediaType(http.DetectContentType(out))
		}
		if ct == "application/json" || strings.HasSuffix(ct, "+json") || (ct == "text/plain" && looksJSON(out)) {
			if pruned, err := filter.Prune(out, mask); err == nil {
				out = pruned
			} else {
				slog.Warn("apidoc: response is not valid JSON, not filtered", "err", err)
			}
		}
	}
	w.Header().Del("Content-Length")
	w.ResponseWriter.WriteHeader(w.status)
	if len(out) > 0 {
		_, _ = w.ResponseWriter.Write(out)
	}
}

// looksJSON:handler 没设 Content-Type 时,DetectContentType 对 JSON 只会给出 text/plain。
func looksJSON(b []byte) bool {
	b = bytes.TrimSpace(b)
	return len(b) > 0 && (b[0] == '{' || b[0] == '[')
}
