package chi

import (
	"net/http"
	"strings"
	"time"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Metrics 接口监控中间件:记录每个请求的路由、状态码和耗时(不读参数和内容)。
// 第一个 Use,耗时和状态码才包含其它中间件。m 为 nil(没开启监控)时直接放行。
//
//	reg := team.Register(ctx, team.Options{..., Metrics: true})
//	r.Use(chiadapter.Metrics(reg.Metrics()))
func Metrics(m *team.Metrics) func(http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		if m == nil {
			return next
		}
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ww := middleware.NewWrapResponseWriter(w, r.ProtoMajor)
			start := time.Now()
			panicked := true
			defer func() {
				status := ww.Status()
				switch {
				case panicked:
					status = http.StatusInternalServerError
				case status == 0:
					status = http.StatusOK
				}
				route := ""
				if rctx := chi.RouteContext(r.Context()); rctx != nil {
					route = rctx.RoutePattern() // 路由匹配完才有
					// 子路由里没匹配到时停在挂载点的通配上,不算接口
					if (status == http.StatusNotFound || status == http.StatusMethodNotAllowed) && strings.HasSuffix(route, "*") &&
						rctx.Routes != nil && rctx.Routes.Find(chi.NewRouteContext(), r.Method, r.URL.EscapedPath()) == "" {
						route = ""
					}
				}
				m.Observe(r.Method, route, status, time.Since(start))
			}()
			next.ServeHTTP(ww, r)
			panicked = false
		})
	}
}
