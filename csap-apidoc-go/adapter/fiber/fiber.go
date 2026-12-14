package fiber

import (
	"net/http"
	"reflect"
	"runtime"
	"strings"

	"github.com/gofiber/fiber/v2"
	"github.com/gofiber/fiber/v2/middleware/adaptor"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/devtools"
)

// Router 包装 fiber 的路由组:注册路由的同时把文档声明登记到 Doc。
//
//	doc := apidoc.New(apidoc.Options{})
//	app := fiber.New()
//	app.Use(fiberadapter.ResponseFilter(doc))
//	r := fiberadapter.Mount(app, doc)
//	r.Get("/users/:id", apidoc.Op("UserController", "get").Req(GetUserReq{}).Resp(User{}), getUser)
//
// 直接用 app.Get 注册、没有声明的路由,也会出现在文档里(只有方法和路径)。
type Router struct {
	r      fiber.Router
	doc    *apidoc.Doc
	prefix string
}

// Mount 在 app 上挂文档接口(/csap/apidoc*、/csap/openapi.json、/csap-api.html 及静态资源),
// 并让 Doc 从 app 收集未声明的路由。返回根路由的包装。
func Mount(app *fiber.App, doc *apidoc.Doc) *Router {
	h := adaptor.HTTPHandler(doc.Handler())
	for _, p := range doc.Paths() {
		app.Get(fiberPath(p), h) // Get 同时注册 HEAD
	}
	for _, mp := range doc.MethodPaths() { // 开启 Mock / Schema 导入时才有
		if mp.Method == "*" {
			app.All(fiberPath(mp.Path), h)
		} else {
			app.Add(mp.Method, fiberPath(mp.Path), h)
		}
	}
	doc.SetRouteSource(func() []apidoc.Route {
		var out []apidoc.Route
		for _, rt := range app.GetRoutes(true) { // true:不含 Use 中间件
			switch rt.Method {
			case fiber.MethodGet, fiber.MethodPost, fiber.MethodPut, fiber.MethodDelete, fiber.MethodPatch, fiber.MethodOptions:
				name := ""
				if n := len(rt.Handlers); n > 0 {
					name = funcName(rt.Handlers[n-1])
				}
				out = append(out, apidoc.Route{Method: rt.Method, Path: docRoute(rt.Path), Handler: name})
			}
		}
		return out
	})
	return &Router{r: app, doc: doc}
}

// MountDevtools 在 app 上挂后台管理(/csap/yaml/*、/devtools/*、/devtools-ui 及其静态资源)。
// dt 由 devtools.New 创建,必须配置鉴权;建议只在开发、测试环境或内网挂载。
// 请求体大小同时受 fiber.Config.BodyLimit 限制(默认 4MB)。
func MountDevtools(app *fiber.App, dt *devtools.Devtools) {
	h := adaptor.HTTPHandler(dt)
	for _, rt := range dt.Routes() {
		if rt.Method == http.MethodHead {
			continue // Get 已经注册了 HEAD
		}
		if rt.Method == http.MethodGet {
			app.Get(fiberPath(rt.Path), h)
		} else {
			app.Add(rt.Method, fiberPath(rt.Path), h)
		}
	}
}

// fiberPath 把 gin 风格的通配(/a/*rest)转成 fiber 的写法(/a/*)。
func fiberPath(p string) string {
	if i := strings.Index(p, "/*"); i >= 0 {
		return p[:i+2]
	}
	return p
}

// docRoute 是路由在文档里的写法:去掉参数的约束和可选标记(:id<int>? -> :id),通配 * 记成 *path。
func docRoute(p string) string {
	if strings.ContainsAny(p, "<?") {
		segs := strings.Split(p, "/")
		for i, s := range segs {
			if !strings.HasPrefix(s, ":") {
				continue
			}
			if a, b := strings.IndexByte(s, '<'), strings.LastIndexByte(s, '>'); a >= 0 && b > a {
				s = s[:a] + s[b+1:]
			}
			segs[i] = strings.TrimSuffix(s, "?")
		}
		p = strings.Join(segs, "/")
	}
	if strings.HasSuffix(p, "/*") {
		p += "path"
	}
	return p
}

// joinPaths 与 fiber 拼接路由组前缀的方式一致。
func joinPaths(prefix, p string) string {
	if p != "" {
		if p[0] != '/' {
			p = "/" + p
		}
		p = strings.TrimRight(prefix, "/") + p
	} else {
		p = prefix
	}
	if p == "" || p[0] != '/' {
		p = "/" + p
	}
	return p
}

// Wrap 包装一个已有的路由组。fiber.Router 不暴露自己的前缀,prefix 要传它相对当前 Router 的路径。
func (r *Router) Wrap(g fiber.Router, prefix string) *Router {
	return &Router{r: g, doc: r.doc, prefix: joinPaths(r.prefix, prefix)}
}

// Group 新建子路由组,用法同 fiber 的 Group。
func (r *Router) Group(prefix string, handlers ...fiber.Handler) *Router {
	return r.Wrap(r.r.Group(prefix, handlers...), prefix)
}

// Use 添加中间件,作用于本组前缀下的路由(fiber 的 Use 语义)。
func (r *Router) Use(handlers ...fiber.Handler) *Router {
	for _, h := range handlers {
		r.r.Use(h)
	}
	return r
}

// Fiber 返回底层的 fiber.Router。
func (r *Router) Fiber() fiber.Router { return r.r }

// Handle 注册路由并登记文档。op 可以为 nil。handlers 的最后一个是业务 handler,
// 分组名、接口名留空时按它的函数名推断。
func (r *Router) Handle(method, path string, op *apidoc.Operation, handlers ...fiber.Handler) *Router {
	method = strings.ToUpper(method)
	if method == fiber.MethodGet {
		r.r.Get(path, handlers...) // 与 fiber 一致:同时注册 HEAD
	} else {
		r.r.Add(method, path, handlers...)
	}
	name := ""
	if len(handlers) > 0 {
		name = funcName(handlers[len(handlers)-1])
	}
	r.doc.Register(method, docRoute(joinPaths(r.prefix, path)), op, name)
	return r
}

func (r *Router) Get(p string, op *apidoc.Operation, h ...fiber.Handler) *Router {
	return r.Handle(fiber.MethodGet, p, op, h...)
}

func (r *Router) Post(p string, op *apidoc.Operation, h ...fiber.Handler) *Router {
	return r.Handle(fiber.MethodPost, p, op, h...)
}

func (r *Router) Put(p string, op *apidoc.Operation, h ...fiber.Handler) *Router {
	return r.Handle(fiber.MethodPut, p, op, h...)
}

func (r *Router) Delete(p string, op *apidoc.Operation, h ...fiber.Handler) *Router {
	return r.Handle(fiber.MethodDelete, p, op, h...)
}

func (r *Router) Patch(p string, op *apidoc.Operation, h ...fiber.Handler) *Router {
	return r.Handle(fiber.MethodPatch, p, op, h...)
}

func funcName(h fiber.Handler) string {
	if h == nil {
		return ""
	}
	if fn := runtime.FuncForPC(reflect.ValueOf(h).Pointer()); fn != nil {
		return fn.Name()
	}
	return ""
}
