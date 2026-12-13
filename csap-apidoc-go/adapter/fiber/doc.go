// Package fiber 是 gofiber/fiber(v2)适配:收集路由、挂文档与管理接口、安装返回字段过滤和请求校验中间件。
//
// fiber 基于 fasthttp,中间件与 net/http 不同:返回过滤直接改写 fasthttp 已缓冲的响应体;
// 请求校验把请求转成 *http.Request 交给 validate 包,业务代码仍从 fiber.Ctx 读原来的请求体。
//
// 本包是独立的 Go module,只有用 fiber 的项目才需要引入:
//
//	go get github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/fiber
package fiber
