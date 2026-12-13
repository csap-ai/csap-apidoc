package echo

import (
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	"github.com/labstack/echo/v4"
	"github.com/labstack/echo/v4/middleware"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/adaptertest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
)

func build(groupLevel bool) func(*testing.T, adaptertest.Config) http.Handler {
	return func(_ *testing.T, cfg adaptertest.Config) http.Handler {
		e := echo.New()
		var mws []echo.MiddlewareFunc
		if cfg.Filter {
			mws = append(mws, ResponseFilter(cfg.Doc))
		}
		if cfg.Validator != nil {
			mws = append(mws, RequestValidator(cfg.Validator))
		}
		if !groupLevel {
			e.Use(mws...)
			mws = nil
		}
		api := Mount(e, cfg.Doc).Group("/api", mws...)
		for _, rt := range cfg.Routes {
			api.Handle(rt.Method, rt.Path, rt.Op, func(c echo.Context) error {
				body, _ := io.ReadAll(c.Request().Body)
				rep := rt.Handler(adaptertest.Ctx{Param: c.Param, Query: c.QueryParam, Body: body})
				if rep.ContentType != "" {
					c.Response().Header().Set("Content-Type", rep.ContentType)
				}
				c.Response().WriteHeader(rep.Status)
				_, err := c.Response().Write([]byte(rep.Body))
				return err
			})
		}
		if cfg.Undeclared {
			e.DELETE("/raw/:id", func(echo.Context) error { return nil })
		}
		if cfg.Devtools != nil {
			MountDevtools(e, cfg.Devtools)
		}
		return e
	}
}

func TestConformance(t *testing.T) {
	t.Run("Use", func(t *testing.T) { adaptertest.Run(t, adaptertest.Harness{Build: build(false)}) })
	t.Run("Group", func(t *testing.T) { adaptertest.Run(t, adaptertest.Harness{Build: build(true)}) })
}

type userCtl struct{}

func (userCtl) Get(c echo.Context) error { return c.NoContent(204) }

type user struct {
	ID   int64  `json:"id"`
	Name string `json:"name"`
}

func filterDoc() *apidoc.Doc {
	return apidoc.New(apidoc.Options{Strategies: []strategy.Strategy{strategy.NewMemory(strategy.Rules{
		"U.get": {Response: map[string]strategy.FieldRule{"id": {Include: model.Bool(true)}}},
	})}})
}

func TestGroupsNamesAndWildcard(t *testing.T) {
	e := echo.New()
	doc := apidoc.New(apidoc.Options{})
	r := Mount(e, doc)
	r.Wrap(e.Group("/admin")).Group("/v1").Use(middleware.RequestID()).GET("/users/:id", nil, userCtl{}.Get)
	r.PUT("/files/*", apidoc.Op("F", "put"), func(echo.Context) error { return nil })
	r.PATCH("/p", apidoc.Op("F", "patch"), userCtl{}.Get).DELETE("/p", apidoc.Op("F", "delete"), userCtl{}.Get)

	group := "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/echo.userCtl"
	m := doc.Snapshot().Method(group, group+".Get")
	if m == nil || m.ApiPath[0] != "/admin/v1/users/{id}" {
		t.Fatalf("inferred: %+v", m)
	}
	if f := doc.Snapshot().Method("F", "F.put"); f == nil || f.ApiPath[0] != "/files/{path}" {
		t.Fatalf("wildcard: %+v", f)
	}
	n := 0
	for _, c := range doc.Snapshot().Doc.ApiList {
		n += len(c.MethodList)
	}
	if n != 4 { // 路由组 Use 产生的 RouteNotFound 路由不进文档
		t.Fatalf("routes: %d", n)
	}
	if rec := adaptertest.Do(e, "HEAD", "/csap/apidoc", ""); rec.Code != 200 {
		t.Fatalf("head: %d", rec.Code)
	}
}

func TestErrorsAndPanics(t *testing.T) {
	doc := filterDoc()
	e := echo.New()
	e.Use(middleware.Recover(), ResponseFilter(doc))
	r := Mount(e, doc)
	op := apidoc.Op("U", "get").Resp(user{})
	r.GET("/u", op, func(c echo.Context) error {
		switch c.QueryParam("m") {
		case "err":
			return echo.NewHTTPError(400, "bad")
		case "written":
			_ = c.JSON(200, user{ID: 1, Name: "secret"})
			return errors.New("after write")
		case "panic":
			_ = c.JSON(200, user{ID: 1, Name: "secret"})
			panic("boom")
		case "empty":
			return nil
		}
		return c.JSON(200, user{ID: 1, Name: "secret"})
	})
	if rec := adaptertest.Do(e, "GET", "/u?m=err", ""); rec.Code != 400 || !strings.Contains(rec.Body.String(), "bad") {
		t.Fatalf("returned error: %d %s", rec.Code, rec.Body)
	}
	if rec := adaptertest.Do(e, "GET", "/u?m=written", ""); rec.Code != 200 || strings.TrimSpace(rec.Body.String()) != `{"id":1}` {
		t.Fatalf("written then error: %d %s", rec.Code, rec.Body)
	}
	if rec := adaptertest.Do(e, "GET", "/u?m=panic", ""); rec.Code != 500 || strings.Contains(rec.Body.String(), "secret") {
		t.Fatalf("panic: %d %s", rec.Code, rec.Body)
	}
	if rec := adaptertest.Do(e, "GET", "/u?m=empty", ""); rec.Code != 200 || rec.Body.Len() != 0 {
		t.Fatalf("empty: %d %s", rec.Code, rec.Body)
	}
}

func TestHelpers(t *testing.T) {
	if echoPath("/a/*rest") != "/a/*" || echoPath("/a/:id") != "/a/:id" || docRoute("/a/*") != "/a/*path" {
		t.Fatal("paths")
	}
}
