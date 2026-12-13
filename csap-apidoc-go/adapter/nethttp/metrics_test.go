package nethttp

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/metricstest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func TestMetrics(t *testing.T) {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /orders/{id}", func(w http.ResponseWriter, r *http.Request) {
		switch r.PathValue("id") {
		case "0":
			http.Error(w, "no", http.StatusNotFound)
		case "boom":
			panic("boom")
		default:
			_, _ = w.Write([]byte("ok"))
		}
	})
	if Metrics(nil, mux) != http.Handler(mux) {
		t.Error("关闭时应原样返回 mux")
	}
	got := metricstest.Collect(t, func(m *team.Metrics) {
		h := Metrics(m, mux)
		for _, p := range []string{"/orders/1", "/orders/0", "/orders/boom", "/none"} {
			func() {
				defer func() { _ = recover() }()
				h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, p, nil))
			}()
		}
		h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "/orders/1", nil))
	})
	want := metricstest.Stat{Count: 3, S4xx: 1, S5xx: 1}
	if len(got) != 1 || got["GET /orders/{id}"] != want {
		t.Errorf("got %+v", got)
	}
}
