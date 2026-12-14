package fiber

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gofiber/fiber/v2"
	"github.com/gofiber/fiber/v2/middleware/recover"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/metricstest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func TestMetrics(t *testing.T) {
	got := metricstest.Collect(t, func(m *team.Metrics) {
		app := fiber.New()
		app.Use(Metrics(m), recover.New())
		g := app.Group("/api")
		g.Get("/orders/:id", func(c *fiber.Ctx) error {
			switch c.Params("id") {
			case "0":
				return fiber.ErrNotFound
			case "bad":
				return c.SendStatus(http.StatusBadRequest)
			case "err":
				return errors.New("boom")
			case "boom":
				panic("boom")
			}
			return c.SendString("ok")
		})
		for _, p := range []string{"/api/orders/1", "/api/orders/0", "/api/orders/bad", "/api/orders/err", "/api/orders/boom", "/api/none", "/none"} {
			res, err := app.Test(httptest.NewRequest(http.MethodGet, p, nil))
			if err != nil {
				t.Fatal(err)
			}
			_ = res.Body.Close()
		}
		res, err := app.Test(httptest.NewRequest(http.MethodPost, "/api/orders/1", nil))
		if err != nil {
			t.Fatal(err)
		}
		_ = res.Body.Close()
	})
	// fiber 的 GET 路由同时注册了 HEAD,这里只发 GET
	want := metricstest.Stat{Count: 5, S4xx: 2, S5xx: 2}
	if len(got) != 1 || got["GET /api/orders/{id}"] != want {
		t.Errorf("got %+v", got)
	}
}
