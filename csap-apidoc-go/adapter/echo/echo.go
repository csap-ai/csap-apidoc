package echo

import (
	"net/http"
	"reflect"
	"runtime"
	"strings"

	"github.com/labstack/echo/v4"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/devtools"
)

// registrar 是 *echo.Echo 和 *echo.Group 共有的注册方法。
type registrar interface {
	Add(method, path string, handler echo.HandlerFunc, middleware ...echo.MiddlewareFunc) *echo.Route
	Group(prefix string, middleware ...echo.MiddlewareFunc) *echo.Group
	Use(middleware ...echo.MiddlewareFunc)
}

// Router 包装 echo 或它的路由组:注册路由的同时把文档声明登记到 Doc。
//
//	doc := apidoc.New(apidoc.Options{})
//	e := echo.New()
//	r := echoadapter.Mount(e, doc)
//	r.GET("/users/:id", apidoc.Op("UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
//
// 直接用 e.GET 注册、没有声明的路由,也会出现在文档里(只有方法和路径)。
type Router struct {
	r   registrar
	doc *apidoc.Doc
}

// Mount 在 e 上挂文档接口(/csap/apidoc*、/csap/openapi.json、/csap-api.html 及静态资源),
// 并让 Doc 从 e 收集未声明的路由。返回根路由的包装。
// echo 的多 Host 路由(e.Host)里的路由不会被收集。
func Mount(e *echo.Echo, doc *apidoc.Doc) *Router {
	h := echo.WrapHandler(doc.Handler())
	for _, p := range doc.Paths() {
		e.GET(echoPath(p), h)
		e.HEAD(echoPath(p), h)
	}
	for _, mp := range doc.MethodPaths() { // 开启 Mock / Schema 导入时才有
		if mp.Method == "*" {
			e.Any(echoPath(mp.Path), h)
		} else {
			e.Add(mp.Method, echoPath(mp.Path), h)
		}
	}
	doc.SetRouteSource(func() []apidoc.Route {
		var out []apidoc.Route
		for _, rt := range e.Routes() {
			switch rt.Method {
			// HEAD、CONNECT 等和 echo 内部的 RouteNotFound 路由不进文档
			case http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch, http.MethodOptions:
				out = append(out, apidoc.Route{Method: rt.Method, Path: docRoute(rt.Path), Handler: rt.Name})
			}
		}
		return out
	})
	return &Router{r: e, doc: doc}
}

// MountDevtools 在 e 上挂后台管理(/csap/yaml/*、/devtools/*、/devtools-ui 及其静态资源)。
// dt 由 devtools.New 创建,必须配置鉴权;建议只在开发、测试环境或内网挂载。
func MountDevtools(e *echo.Echo, dt *devtools.Devtools) {
	h := echo.WrapHandler(dt)
	for _, rt := range dt.Routes() {
		e.Add(rt.Method, echoPath(rt.Path), h)
	}
}

// echoPath 把 gin 风格的通配(/a/*rest)转成 echo 的写法(/a/*)。
func echoPath(p string) string {
	if i := strings.Index(p, "/*"); i >= 0 {
		return p[:i+2]
	}
	return p
}

// docRoute 是路由在文档里的写法:echo 的无名通配 * 记成 *path,文档里显示为 {path}。
func docRoute(p string) string {
	if strings.HasSuffix(p, "/*") {
		return p + "path"
	}
	return p
}

// Wrap 包装一个已有的路由组(例如带鉴权中间件的 /api 组)。
func (r *Router) Wrap(g *echo.Group) *Router { return &Router{r: g, doc: r.doc} }

// Group 新建子路由组,用法同 echo 的 Group。
func (r *Router) Group(prefix string, middleware ...echo.MiddlewareFunc) *Router {
	return &Router{r: r.r.Group(prefix, middleware...), doc: r.doc}
}

// Use 添加中间件,同 echo 的 Use。
func (r *Router) Use(middleware ...echo.MiddlewareFunc) *Router {
	r.r.Use(middleware...)
	return r
}

// Handle 注册路由并登记文档。op 可以为 nil。参数顺序与 echo 一致:业务 handler 在前,中间件在后。
// 分组名、接口名留空时按 handler 的函数名推断。
func (r *Router) Handle(method, path string, op *apidoc.Operation, h echo.HandlerFunc, middleware ...echo.MiddlewareFunc) *Router {
	rt := r.r.Add(method, path, h, middleware...) // rt.Path 带上了路由组前缀
	r.doc.Register(method, docRoute(rt.Path), op, runtime.FuncForPC(reflect.ValueOf(h).Pointer()).Name())
	return r
}

func (r *Router) GET(p string, op *apidoc.Operation, h echo.HandlerFunc, m ...echo.MiddlewareFunc) *Router {
	return r.Handle(http.MethodGet, p, op, h, m...)
}

func (r *Router) POST(p string, op *apidoc.Operation, h echo.HandlerFunc, m ...echo.MiddlewareFunc) *Router {
	return r.Handle(http.MethodPost, p, op, h, m...)
}

func (r *Router) PUT(p string, op *apidoc.Operation, h echo.HandlerFunc, m ...echo.MiddlewareFunc) *Router {
	return r.Handle(http.MethodPut, p, op, h, m...)
}

func (r *Router) DELETE(p string, op *apidoc.Operation, h echo.HandlerFunc, m ...echo.MiddlewareFunc) *Router {
	return r.Handle(http.MethodDelete, p, op, h, m...)
}

func (r *Router) PATCH(p string, op *apidoc.Operation, h echo.HandlerFunc, m ...echo.MiddlewareFunc) *Router {
	return r.Handle(http.MethodPatch, p, op, h, m...)
}
