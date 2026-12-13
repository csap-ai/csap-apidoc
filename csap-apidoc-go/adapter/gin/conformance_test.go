package gin

import (
	"io"
	"net/http"
	"testing"

	"github.com/gin-gonic/gin"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/adaptertest"
)

func TestConformance(t *testing.T) {
	gin.SetMode(gin.TestMode)
	adaptertest.Run(t, adaptertest.Harness{NoSniff: true, Build: func(_ *testing.T, cfg adaptertest.Config) http.Handler {
		r := gin.New()
		if cfg.Filter {
			r.Use(ResponseFilter(cfg.Doc))
		}
		if cfg.Validator != nil {
			r.Use(RequestValidator(cfg.Validator))
		}
		api := Mount(r, cfg.Doc).Group("/api")
		for _, rt := range cfg.Routes {
			api.Handle(rt.Method, rt.Path, rt.Op, func(c *gin.Context) {
				body, _ := io.ReadAll(c.Request.Body)
				rep := rt.Handler(adaptertest.Ctx{Param: c.Param, Query: c.Query, Body: body})
				if rep.ContentType != "" {
					c.Header("Content-Type", rep.ContentType)
				}
				c.Status(rep.Status)
				_, _ = c.Writer.WriteString(rep.Body)
			})
		}
		if cfg.Undeclared {
			r.DELETE("/raw/:id", func(*gin.Context) {})
		}
		if cfg.Devtools != nil {
			MountDevtools(r, cfg.Devtools)
		}
		return r
	}})
}
