package chi

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/metricstest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func TestMetrics(t *testing.T) {
	got := metricstest.Collect(t, func(m *team.Metrics) {
		r := chi.NewRouter()
		r.Use(Metrics(m), middleware.Recoverer)
		r.Route("/api", func(r chi.Router) {
			r.Get("/orders/{id}", func(w http.ResponseWriter, r *http.Request) {
				switch chi.URLParam(r, "id") {
				case "0":
					w.WriteHeader(http.StatusNotFound)
				case "boom":
					panic("boom")
				default:
					_, _ = w.Write([]byte("ok"))
				}
			})
		})
		r.Get("/files/*", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusNotFound) })
		for _, p := range []string{"/api/orders/1", "/api/orders/0", "/api/orders/boom", "/api/none", "/none", "/files/a.txt"} {
			r.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, p, nil))
		}
	})
	want := map[string]metricstest.Stat{
		"GET /api/orders/{id}": {Count: 3, S4xx: 1, S5xx: 1},
		"GET /files/{*}":       {Count: 1, S4xx: 1},
	}
	if len(got) != len(want) || got["GET /api/orders/{id}"] != want["GET /api/orders/{id}"] || got["GET /files/{*}"] != want["GET /files/{*}"] {
		t.Errorf("got %+v", got)
	}
}
