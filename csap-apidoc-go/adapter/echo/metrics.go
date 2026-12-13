package echo

import (
	"errors"
	"net/http"
	"time"

	"github.com/labstack/echo/v4"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Metrics 接口监控中间件:记录每个请求的路由、状态码和耗时(不读参数和内容)。
// 第一个 Use,耗时和状态码才包含其它中间件。m 为 nil(没开启监控)时直接放行。
//
//	reg := team.Register(ctx, team.Options{..., Metrics: true})
//	e.Use(echoadapter.Metrics(reg.Metrics()))
func Metrics(m *team.Metrics) echo.MiddlewareFunc {
	return func(next echo.HandlerFunc) echo.HandlerFunc {
		if m == nil {
			return next
		}
		return func(c echo.Context) (err error) {
			start := time.Now()
			panicked := true
			defer func() {
				// 没匹配到路由:不算接口。业务代码自己返回这两个错误时路由是注册过的,照常记录
				if (errors.Is(err, echo.ErrNotFound) || errors.Is(err, echo.ErrMethodNotAllowed)) && !registered(c) {
					return
				}
				status := c.Response().Status
				var he *echo.HTTPError
				switch {
				case panicked:
					status = http.StatusInternalServerError
				case err == nil || c.Response().Committed:
				case errors.As(err, &he):
					status = he.Code
				default:
					status = http.StatusInternalServerError
				}
				m.Observe(c.Request().Method, c.Path(), status, time.Since(start))
			}()
			err = next(c)
			panicked = false
			return err
		}
	}
}

// registered 当前请求匹配到的是不是注册过的接口;只在 404 / 405 时才需要查。
func registered(c echo.Context) bool {
	method, path := c.Request().Method, c.Path()
	for _, r := range c.Echo().Routes() {
		if r.Method == method && r.Path == path {
			return true
		}
	}
	return false
}
