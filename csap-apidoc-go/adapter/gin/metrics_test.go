package gin

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/metricstest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func TestMetrics(t *testing.T) {
	gin.SetMode(gin.TestMode)
	got := metricstest.Collect(t, func(m *team.Metrics) {
		// Recovery 装在前面或后面,panic 都记为 500
		for _, mw := range [][]gin.HandlerFunc{{Metrics(m), gin.Recovery()}, {gin.Recovery(), Metrics(m)}} {
			gin.DefaultErrorWriter = nil
			r := gin.New()
			r.Use(mw...)
			r.GET("/orders/:id", func(c *gin.Context) {
				switch c.Param("id") {
				case "0":
					c.Status(http.StatusNotFound)
				case "boom":
					panic("boom")
				default:
					c.String(http.StatusOK, "ok")
				}
			})
			for _, p := range []string{"/orders/1", "/orders/0", "/orders/boom", "/none"} {
				r.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, p, nil))
			}
		}
	})
	want := metricstest.Stat{Count: 6, S4xx: 2, S5xx: 2}
	if len(got) != 1 || got["GET /orders/{id}"] != want {
		t.Errorf("got %+v", got)
	}
}
