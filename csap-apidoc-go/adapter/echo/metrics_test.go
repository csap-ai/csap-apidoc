package echo

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/labstack/echo/v4"
	"github.com/labstack/echo/v4/middleware"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/metricstest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func TestMetrics(t *testing.T) {
	got := metricstest.Collect(t, func(m *team.Metrics) {
		e := echo.New()
		e.Use(Metrics(m), middleware.RecoverWithConfig(middleware.RecoverConfig{DisablePrintStack: true, LogErrorFunc: func(_ echo.Context, err error, _ []byte) error { return err }}))
		g := e.Group("/api", func(next echo.HandlerFunc) echo.HandlerFunc { return next })
		g.GET("/orders/:id", func(c echo.Context) error {
			switch c.Param("id") {
			case "0":
				return echo.ErrNotFound // 业务返回的 404 要算
			case "bad":
				return echo.NewHTTPError(http.StatusBadRequest)
			case "err":
				return errors.New("boom")
			case "boom":
				panic("boom")
			}
			return c.String(http.StatusOK, "ok")
		})
		for _, p := range []string{"/api/orders/1", "/api/orders/0", "/api/orders/bad", "/api/orders/err", "/api/orders/boom", "/api/none", "/none"} {
			e.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, p, nil))
		}
		e.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "/api/orders/1", nil))
	})
	want := metricstest.Stat{Count: 5, S4xx: 2, S5xx: 2}
	if len(got) != 1 || got["GET /api/orders/{id}"] != want {
		t.Errorf("got %+v", got)
	}
}
