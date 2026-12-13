package gin

import (
	"net/http"
	"time"

	"github.com/gin-gonic/gin"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Metrics 接口监控中间件:记录每个请求的路由、状态码和耗时(不读参数和内容)。
// 放在最外层,耗时和状态码才包含其它中间件。m 为 nil(没开启监控)时什么都不做。
//
//	reg := team.Register(ctx, team.Options{..., Metrics: true})
//	r.Use(ginadapter.Metrics(reg.Metrics()))
func Metrics(m *team.Metrics) gin.HandlerFunc {
	if m == nil {
		return func(*gin.Context) {}
	}
	return func(c *gin.Context) {
		start := time.Now()
		panicked := true
		defer func() { // 不 recover:panic 照常向外传
			status := c.Writer.Status()
			if panicked {
				status = http.StatusInternalServerError
			}
			m.Observe(c.Request.Method, c.FullPath(), status, time.Since(start))
		}()
		c.Next()
		panicked = false
	}
}
