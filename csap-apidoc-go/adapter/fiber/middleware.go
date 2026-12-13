package fiber

import (
	"bytes"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"net/url"
	"strings"
	"sync/atomic"

	"github.com/gofiber/fiber/v2"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/filter"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// resolver 找出请求命中的接口。app.Use 中间件执行时 c.Route() 还是 Use 路由本身,
// 要按注册顺序自己匹配一次。
type resolver struct {
	cache atomic.Pointer[routeTable]
}

type routeTable struct {
	app      *fiber.App
	handlers uint32 // 注册了新路由后失效
	routes   []fiber.Route
}

func (rs *resolver) routes(app *fiber.App) []fiber.Route {
	n := app.HandlersCount()
	if t := rs.cache.Load(); t != nil && t.app == app && t.handlers == n {
		return t.routes
	}
	t := &routeTable{app: app, handlers: n, routes: app.GetRoutes(true)}
	rs.cache.Store(t)
	return t.routes
}

// resolve 返回命中的接口、文档里的路由写法、fiber 的路由写法。
func (rs *resolver) resolve(c *fiber.Ctx, doc *apidoc.Doc) (*apidoc.Endpoint, string, *fiber.Route) {
	cfg := c.App().Config()
	path := c.Path()
	if !cfg.StrictRouting && len(path) > 1 {
		path = strings.TrimRight(path, "/")
	}
	method := c.Method()
	snap := doc.Snapshot()
	lookup := func(rt *fiber.Route) (*apidoc.Endpoint, string) {
		p := docRoute(rt.Path)
		ep := snap.Endpoint(method, p)
		if ep == nil && method == fiber.MethodHead {
			ep = snap.Endpoint(fiber.MethodGet, p)
		}
		return ep, p
	}
	// 路由级中间件,或 handler 执行完之后:当前路由就是命中的接口
	if cur := c.Route(); cur != nil && fiber.RoutePatternMatch(path, cur.Path, cfg) {
		if ep, p := lookup(cur); ep != nil {
			return ep, p, cur
		}
	}
	routes := rs.routes(c.App())
	for i := range routes {
		rt := &routes[i]
		if rt.Method == method && fiber.RoutePatternMatch(path, rt.Path, cfg) {
			ep, p := lookup(rt)
			return ep, p, rt // 只看第一个匹配的路由,与 fiber 的匹配顺序一致
		}
	}
	return nil, "", nil
}

// ResponseFilter 返回字段过滤中间件:接口配置了返回规则时,按白名单裁剪 JSON 返回,
// 代码里返回了、但规则没放行的字段不输出。没有规则的接口不受影响。规则热更新后下一个请求即生效。
//
//	app.Use(fiberadapter.ResponseFilter(doc))
//
// 默认只裁剪 2xx 响应,4xx/5xx 的错误体原样输出;可用 apidoc.Options.ShouldFilter 自定义(再按响应体细判用 ShouldFilterBody),
// 用 apidoc.Options.FilterEndpoints 按接口关闭。传给这些钩子的 *http.Request 由 fiber 请求转换而来,只在钩子执行期间有效。
// app.Use、路由组和单个路由上都可以用。流式响应(SetBodyStreamWriter)不过滤。
// compress 中间件应放在本中间件之前(外层);放在内层时这里会解压后过滤,返回不再压缩。
func ResponseFilter(doc *apidoc.Doc) fiber.Handler {
	rs := &resolver{}
	return func(c *fiber.Ctx) error {
		err := c.Next()
		res := c.Response()
		if res.IsBodyStream() {
			return err
		}
		body := res.Body()
		// 内层中间件(如 compress)可能已经压缩过,先解压,否则过滤不到
		encoded := len(res.Header.ContentEncoding()) > 0
		if encoded {
			plain, derr := res.BodyUncompressed()
			if derr != nil {
				slog.Warn("apidoc: cannot decode response, not filtered", "err", derr)
				return err
			}
			body = plain
		}
		if len(body) == 0 {
			return err
		}
		ep, _, _ := rs.resolve(c, doc)
		if ep == nil || ep.ResponseMask == nil {
			return err
		}
		ct, _, _ := mime.ParseMediaType(string(res.Header.ContentType()))
		// fasthttp 没设 Content-Type 时默认是 text/plain
		if ct != "application/json" && !strings.HasSuffix(ct, "+json") && !(ct == "text/plain" && looksJSON(body)) {
			return err
		}
		r, cerr := httpRequest(c)
		if cerr != nil {
			slog.Warn("apidoc: cannot convert request, filtering by rules", "err", cerr)
		}
		status := res.StatusCode()
		if r != nil && (!doc.ShouldFilter(r, status) || !doc.ShouldFilterBody(r, status, body)) {
			return err
		}
		if pruned, perr := filter.Prune(body, ep.ResponseMask); perr == nil {
			res.SetBody(pruned)
			if encoded {
				res.Header.Del(fiber.HeaderContentEncoding)
			}
		} else {
			slog.Warn("apidoc: response is not valid JSON, not filtered", "err", perr)
		}
		return err
	}
}

// RequestValidator 请求参数校验中间件,模式(关闭 / 观察 / 拦截)见 validate.Options。
// app.Use、路由组和单个路由上都可以用。校验读的是请求体的副本,handler 照常用 c.Body / c.BodyParser。
//
//	v := validate.New(doc, validate.Options{Mode: validate.Observe})
//	app.Use(fiberadapter.RequestValidator(v))
func RequestValidator(v *validate.Validator) fiber.Handler {
	rs := &resolver{}
	return func(c *fiber.Ctx) error {
		ep, route, rt := rs.resolve(c, v.Doc())
		if ep == nil || len(ep.Checks) == 0 {
			return c.Next()
		}
		r, err := httpRequest(c)
		if err != nil {
			return fiber.NewError(fiber.StatusBadRequest, err.Error())
		}
		w := &recorder{header: http.Header{}}
		if v.Handle(w, r, route, pathParam(c, rt)) {
			return c.Next()
		}
		w.writeTo(c)
		return nil
	}
}

// pathParam 取路径参数。当前路由就是命中的路由时用 c.Params;在 app.Use 里则按路由写法从路径里拆。
func pathParam(c *fiber.Ctx, rt *fiber.Route) func(string) string {
	cur := c.Route()
	current := cur != nil && cur.Path == rt.Path
	return func(name string) string {
		if current {
			if s := c.Params(name); s != "" || name != "path" {
				return s
			}
			return c.Params("*")
		}
		segs := strings.Split(c.Path(), "/")
		for i, p := range strings.Split(rt.Path, "/") {
			if i >= len(segs) {
				break
			}
			if p == "*" && name == "path" {
				return strings.Join(segs[i:], "/")
			}
			// 一段里混合多个参数(:from-:to)的写法这里不拆,不做路径参数校验
			if docRoute(p) == ":"+name {
				return segs[i]
			}
		}
		return ""
	}
}

// httpRequest 把 fiber 请求转成 *http.Request(字符串都是副本,请求体是解压后的内容,与 c.Body 一致)。
func httpRequest(c *fiber.Ctx) (*http.Request, error) {
	uri := string(c.Request().URI().RequestURI())
	u, err := url.ParseRequestURI(uri)
	if err != nil {
		return nil, err
	}
	body := bytes.Clone(c.Body())
	r := &http.Request{
		Method:        strings.Clone(c.Method()),
		URL:           u,
		RequestURI:    uri,
		Proto:         "HTTP/1.1",
		ProtoMajor:    1,
		ProtoMinor:    1,
		Host:          string(c.Request().Host()),
		Header:        http.Header{},
		Body:          io.NopCloser(bytes.NewReader(body)),
		ContentLength: int64(len(body)),
		RemoteAddr:    c.Context().RemoteAddr().String(),
	}
	c.Request().Header.VisitAll(func(k, val []byte) { r.Header.Add(string(k), string(val)) })
	r.Header.Del("Content-Encoding")
	return r.WithContext(c.UserContext()), nil
}

// recorder 收下校验失败时写出的响应,再搬到 fiber 上。
type recorder struct {
	header http.Header
	buf    bytes.Buffer
	status int
}

func (w *recorder) Header() http.Header { return w.header }

func (w *recorder) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
}

func (w *recorder) Write(b []byte) (int, error) {
	w.WriteHeader(http.StatusOK)
	return w.buf.Write(b)
}

func (w *recorder) writeTo(c *fiber.Ctx) {
	w.WriteHeader(http.StatusOK)
	res := c.Response()
	for k, vs := range w.header {
		res.Header.Del(k)
		for _, val := range vs {
			res.Header.Add(k, val)
		}
	}
	res.SetStatusCode(w.status)
	res.SetBody(w.buf.Bytes())
}

// looksJSON 判断没设 Content-Type 的返回是不是 JSON。
func looksJSON(b []byte) bool {
	b = bytes.TrimSpace(b)
	return len(b) > 0 && (b[0] == '{' || b[0] == '[')
}
