package chi

import (
	"net/http"
	"reflect"
	"runtime"
	"sort"
	"strings"

	"github.com/go-chi/chi/v5"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/devtools"
)

// Router 包装 chi.Router:注册路由的同时把文档声明登记到 Doc。
//
//	doc := apidoc.New(apidoc.Options{})
//	r := chi.NewRouter()
//	r.Use(chiadapter.ResponseFilter(doc)) // chi 要求中间件在注册路由(包括 Mount)之前添加
//	m := chiadapter.Mount(r, doc)
//	m.Get("/users/{id}", apidoc.Op("UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
//
// 直接用 r.Get 注册、没有声明的路由,也会出现在文档里(只有方法和路径;不限方法的 Handle 按 GET 显示)。
type Router struct {
	r      chi.Router
	doc    *apidoc.Doc
	prefix string
}

// Mount 在 r 上挂文档接口(/csap/apidoc*、/csap/openapi.json、/csap-api.html 及静态资源),
// 并让 Doc 从 r 收集未声明的路由。r 应该是根路由。返回它的包装。
func Mount(r chi.Router, doc *apidoc.Doc) *Router {
	h := doc.Handler()
	for _, p := range doc.Paths() {
		r.Method(http.MethodGet, chiPath(p), h)
		r.Method(http.MethodHead, chiPath(p), h)
	}
	for _, mp := range doc.MethodPaths() { // 开启 Mock / Schema 导入时才有
		if mp.Method == "*" {
			r.Handle(chiPath(mp.Path), h)
		} else {
			r.Method(mp.Method, chiPath(mp.Path), h)
		}
	}
	doc.SetRouteSource(func() []apidoc.Route { return routes(r, "") })
	return &Router{r: r, doc: doc}
}

// MountDevtools 在 r 上挂后台管理(/csap/yaml/*、/devtools/*、/devtools-ui 及其静态资源)。
// dt 由 devtools.New 创建,必须配置鉴权;建议只在开发、测试环境或内网挂载。
func MountDevtools(r chi.Router, dt *devtools.Devtools) {
	for _, rt := range dt.Routes() {
		r.Method(rt.Method, chiPath(rt.Path), dt)
	}
}

// routes 遍历 chi 的路由树。不用 chi.Walk:它对 Route(...) 里的 "/" 给出带斜杠的路径,与声明的写法对不上。
func routes(rs chi.Routes, prefix string) []apidoc.Route {
	var out []apidoc.Route
	for _, rt := range rs.Routes() {
		if rt.SubRoutes != nil {
			out = append(out, routes(rt.SubRoutes, prefix+strings.TrimSuffix(rt.Pattern, "/*"))...)
			continue
		}
		p := docRoute(joinPaths(prefix, rt.Pattern))
		if h, all := rt.Handlers["*"]; all { // Handle / HandleFunc / Mount 普通 handler:按 GET 显示
			out = append(out, apidoc.Route{Method: http.MethodGet, Path: p, Handler: handlerName(h)})
			continue
		}
		for method, h := range rt.Handlers {
			switch method {
			case http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch, http.MethodOptions:
				out = append(out, apidoc.Route{Method: method, Path: p, Handler: handlerName(h)})
			}
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Path != out[j].Path {
			return out[i].Path < out[j].Path
		}
		return out[i].Method < out[j].Method
	})
	return out
}

// chiPath 把 gin 风格的路径(/a/*rest、/a/:id)转成 chi 的写法(/a/*、/a/{id})。
func chiPath(p string) string {
	if i := strings.Index(p, "/*"); i >= 0 {
		p = p[:i+2]
	}
	segs := strings.Split(p, "/")
	for i, s := range segs {
		if strings.HasPrefix(s, ":") {
			segs[i] = "{" + s[1:] + "}"
		}
	}
	return strings.Join(segs, "/")
}

// docRoute 是路由在文档里的写法:去掉参数的正则约束({id:[0-9]+} -> {id}),通配 * 记成 *path。
func docRoute(p string) string {
	if strings.Contains(p, ":") {
		segs := strings.Split(p, "/")
		for i, s := range segs {
			a := strings.IndexByte(s, '{')
			c := strings.IndexByte(s, ':')
			if b := strings.LastIndexByte(s, '}'); a >= 0 && c > a && b > c {
				segs[i] = s[:c] + s[b:]
			}
		}
		p = strings.Join(segs, "/")
	}
	if strings.HasSuffix(p, "/*") {
		p += "path"
	}
	return p
}

// joinPaths 按 chi 的规则拼接:子路由里的 "/" 就是前缀本身。
func joinPaths(prefix, p string) string {
	prefix = strings.TrimSuffix(prefix, "/")
	if prefix == "" {
		if p == "" {
			return "/"
		}
		return p
	}
	if p == "" || p == "/" {
		return prefix
	}
	return prefix + p
}

// Chi 返回底层的 chi.Router。
func (m *Router) Chi() chi.Router { return m.r }

// Wrap 包装一个已有的子路由。chi 的子路由不知道自己挂在哪里,prefix 要传它相对当前 Router 的挂载路径。
func (m *Router) Wrap(sub chi.Router, prefix string) *Router {
	return &Router{r: sub, doc: m.doc, prefix: joinPaths(m.prefix, prefix)}
}

// Route 同 chi 的 Route:在 pattern 下挂一个子路由。
func (m *Router) Route(pattern string, fn func(*Router)) *Router {
	var sub *Router
	m.r.Route(pattern, func(r chi.Router) {
		sub = m.Wrap(r, pattern)
		if fn != nil {
			fn(sub)
		}
	})
	return sub
}

// Group 同 chi 的 Group:同一路径下的一组路由,可以有自己的中间件。
func (m *Router) Group(fn func(*Router)) *Router {
	var sub *Router
	m.r.Group(func(r chi.Router) {
		sub = &Router{r: r, doc: m.doc, prefix: m.prefix}
		if fn != nil {
			fn(sub)
		}
	})
	return sub
}

// With 同 chi 的 With:返回带额外中间件的路由。
func (m *Router) With(middlewares ...func(http.Handler) http.Handler) *Router {
	return &Router{r: m.r.With(middlewares...), doc: m.doc, prefix: m.prefix}
}

// Use 同 chi 的 Use:必须在本路由注册任何路由之前调用(根路由在 Mount 之后不能再 Use)。
func (m *Router) Use(middlewares ...func(http.Handler) http.Handler) *Router {
	m.r.Use(middlewares...)
	return m
}

// Method 注册路由并登记文档。op 可以为 nil。分组名、接口名留空时按 handler 的函数名推断。
func (m *Router) Method(method, pattern string, op *apidoc.Operation, h http.Handler) *Router {
	m.r.Method(method, pattern, h)
	m.doc.Register(method, docRoute(joinPaths(m.prefix, pattern)), op, handlerName(h))
	return m
}

func (m *Router) Get(p string, op *apidoc.Operation, h http.HandlerFunc) *Router {
	return m.Method(http.MethodGet, p, op, h)
}

func (m *Router) Post(p string, op *apidoc.Operation, h http.HandlerFunc) *Router {
	return m.Method(http.MethodPost, p, op, h)
}

func (m *Router) Put(p string, op *apidoc.Operation, h http.HandlerFunc) *Router {
	return m.Method(http.MethodPut, p, op, h)
}

func (m *Router) Delete(p string, op *apidoc.Operation, h http.HandlerFunc) *Router {
	return m.Method(http.MethodDelete, p, op, h)
}

func (m *Router) Patch(p string, op *apidoc.Operation, h http.HandlerFunc) *Router {
	return m.Method(http.MethodPatch, p, op, h)
}

// handlerName 返回 handler 函数名,用于推断分组和接口名;不是函数时返回空串。
func handlerName(h http.Handler) string {
	if c, ok := h.(*chi.ChainHandler); ok {
		h = c.Endpoint
	}
	v := reflect.ValueOf(h)
	if v.Kind() != reflect.Func || v.IsNil() {
		return ""
	}
	if fn := runtime.FuncForPC(v.Pointer()); fn != nil {
		return fn.Name()
	}
	return ""
}
