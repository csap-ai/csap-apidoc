package nethttp

import (
	"io"
	"net/http"
	"strings"
	"testing"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/adaptertest"
)

func TestConformance(t *testing.T) {
	adaptertest.Run(t, adaptertest.Harness{NoUndeclared: true, Build: func(_ *testing.T, cfg adaptertest.Config) http.Handler {
		mux := http.NewServeMux()
		m := Mount(mux, cfg.Doc)
		if cfg.Filter {
			m.Use(ResponseFilter(cfg.Doc))
		}
		if cfg.Validator != nil {
			m.Use(RequestValidator(cfg.Validator))
		}
		api := m.Group("/api")
		for _, rt := range cfg.Routes {
			path := strings.ReplaceAll(rt.Path, ":id", "{id}")
			api.HandleFunc(rt.Method+" "+path, rt.Op, func(w http.ResponseWriter, r *http.Request) {
				body, _ := io.ReadAll(r.Body)
				rep := rt.Handler(adaptertest.Ctx{Param: r.PathValue, Query: r.URL.Query().Get, Body: body})
				if rep.ContentType != "" {
					w.Header().Set("Content-Type", rep.ContentType)
				}
				w.WriteHeader(rep.Status)
				_, _ = io.WriteString(w, rep.Body)
			})
		}
		if cfg.Devtools != nil {
			MountDevtools(mux, cfg.Devtools)
		}
		return mux
	}})
}
