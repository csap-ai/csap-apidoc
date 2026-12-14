package fiber

import (
	"errors"
	"strings"
	"time"

	"github.com/gofiber/fiber/v2"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Metrics 接口监控中间件:记录每个请求的路由、状态码和耗时(不读参数和内容)。
// 第一个 Use,耗时和状态码才包含其它中间件。m 为 nil(没开启监控)时直接放行。
//
//	reg := team.Register(ctx, team.Options{..., Metrics: true})
//	app.Use(fiberadapter.Metrics(reg.Metrics()))
func Metrics(m *team.Metrics) fiber.Handler {
	if m == nil {
		return func(c *fiber.Ctx) error { return c.Next() }
	}
	return func(c *fiber.Ctx) (err error) {
		own := c.Route()
		start := time.Now()
		panicked := true
		defer func() {
			status := c.Response().StatusCode()
			var fe *fiber.Error
			switch {
			case panicked:
				status = fiber.StatusInternalServerError
			case errors.As(err, &fe):
				status = fe.Code
			case err != nil:
				status = fiber.StatusInternalServerError
			}
			route := c.Route()
			// 没匹配到路由:停在中间件自己身上,或是 fiber 自带的 "Cannot GET /x"
			if err != nil && (route == own || (fe != nil && strings.HasPrefix(fe.Message, "Cannot "))) {
				return
			}
			m.Observe(c.Method(), route.Path, status, time.Since(start))
		}()
		err = c.Next()
		panicked = false
		return err
	}
}
