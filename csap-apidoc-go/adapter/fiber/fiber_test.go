package fiber

import (
	"bytes"
	"compress/gzip"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gofiber/fiber/v2"
	"github.com/gofiber/fiber/v2/middleware/compress"
	"github.com/gofiber/fiber/v2/middleware/recover"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/adaptertest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// serve 把 fiber 应用当 http.Handler 测。
func serve(app *fiber.App) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		res, err := app.Test(r, -1)
		if err != nil {
			http.Error(w, err.Error(), 599)
			return
		}
		defer res.Body.Close()
		for k, v := range res.Header {
			w.Header()[k] = v
		}
		w.WriteHeader(res.StatusCode)
		_, _ = io.Copy(w, res.Body)
	})
}

// 中间件的三种装法:app.Use、路由组、单个路由。
func build(where string) func(*testing.T, adaptertest.Config) http.Handler {
	return func(_ *testing.T, cfg adaptertest.Config) http.Handler {
		app := fiber.New()
		var mws []fiber.Handler
		if cfg.Filter {
			mws = append(mws, ResponseFilter(cfg.Doc))
		}
		if cfg.Validator != nil {
			mws = append(mws, RequestValidator(cfg.Validator))
		}
		if where == "app" {
			for _, h := range mws {
				app.Use(h)
			}
		}
		api := Mount(app, cfg.Doc).Group("/api")
		if where == "group" {
			api.Use(mws...)
		}
		for _, rt := range cfg.Routes {
			var chain []fiber.Handler
			if where == "route" {
				chain = append(chain, mws...)
			}
			api.Handle(rt.Method, rt.Path, rt.Op, append(chain, func(c *fiber.Ctx) error {
				rep := rt.Handler(adaptertest.Ctx{Param: func(n string) string { return c.Params(n) }, Query: func(n string) string { return c.Query(n) }, Body: c.Body()})
				if rep.ContentType != "" {
					c.Set("Content-Type", rep.ContentType)
				}
				c.Status(rep.Status)
				if rep.Body == "" {
					return nil
				}
				return c.SendString(rep.Body)
			})...)
		}
		if cfg.Undeclared {
			app.Delete("/raw/:id", func(*fiber.Ctx) error { return nil })
		}
		if cfg.Devtools != nil {
			MountDevtools(app, cfg.Devtools)
		}
		return serve(app)
	}
}

func TestConformance(t *testing.T) {
	for _, where := range []string{"app", "group", "route"} {
		t.Run(where, func(t *testing.T) { adaptertest.Run(t, adaptertest.Harness{Build: build(where)}) })
	}
}

type user struct {
	ID   int64  `json:"id"`
	Name string `json:"name"`
}

type getReq struct {
	ID int64 `in:"path" json:"id"`
}

type createReq struct {
	Name string `json:"name"`
}

func filterDoc() *apidoc.Doc {
	return apidoc.New(apidoc.Options{Strategies: []strategy.Strategy{strategy.NewMemory(strategy.Rules{
		"U.get": {Response: map[string]strategy.FieldRule{"id": {Include: model.Bool(true)}}},
		"U.create": {Request: map[string]strategy.FieldRule{
			"request.name": {Required: model.Bool(true)},
		}},
	})}})
}

const filtered = `{"id":1}`

func writeUser(c *fiber.Ctx) error { return c.JSON(user{ID: 1, Name: "secret"}) }

// fiber 默认不区分大小写和尾斜杠,这些写法都要过滤和校验到。
func TestRoutingVariants(t *testing.T) {
	doc := filterDoc()
	app := fiber.New()
	app.Use(ResponseFilter(doc))
	app.Use(RequestValidator(validate.New(doc, validate.Options{Mode: validate.Enforce})))
	m := Mount(app, doc)
	op := func() *apidoc.Operation { return apidoc.Op("U", "get").Req(getReq{}).Resp(user{}) }
	m.Group("/api").Group("/v1").Get("/users/:id<int>", op(), writeUser)
	m.Get("/q/:id", op(), writeUser)
	m.Get("/opt/:id?", apidoc.Op("U", "get").Resp(user{}), writeUser)
	m.Wrap(app.Group("/w"), "/w").Get("/", apidoc.Op("U", "get").Resp(user{}), writeUser)
	m.Get("/files/*", apidoc.Op("U", "get").Resp(user{}), writeUser)
	h := serve(app)
	for _, p := range []string{"/api/v1/users/5", "/API/v1/Users/5/", "/opt", "/opt/3", "/w", "/w/", "/files/a/b"} {
		if rec := adaptertest.Do(h, "GET", p, ""); rec.Code != 200 || rec.Body.String() != filtered {
			t.Errorf("%s: %d %s", p, rec.Code, rec.Body)
		}
	}
	if rec := adaptertest.Do(h, "GET", "/q/abc", ""); rec.Body.String() != "{}" /* 校验失败 */ {
		t.Errorf("path param in app.Use: %s", rec.Body)
	}
	snap := doc.Snapshot()
	if snap.Endpoint("GET", "/api/v1/users/:id") == nil || snap.Endpoint("GET", "/files/*path") == nil {
		t.Error("doc path: constraints stripped, wildcard named")
	}
	if rec := adaptertest.Do(h, "HEAD", "/w", ""); rec.Code != 200 {
		t.Errorf("head: %d", rec.Code)
	}
}

type userCtl struct{}

func (userCtl) Get(c *fiber.Ctx) error { return c.SendStatus(204) }

func TestNamesAndMethods(t *testing.T) {
	doc := apidoc.New(apidoc.Options{})
	app := fiber.New()
	m := Mount(app, doc)
	m.Put("/users/:id", nil, userCtl{}.Get).Patch("/p", apidoc.Op("P", "patch"), userCtl{}.Get).Delete("/p", apidoc.Op("P", "delete"), userCtl{}.Get)
	app.Get("/undeclared", userCtl{}.Get)
	group := "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/fiber.userCtl"
	if doc.Snapshot().Method(group, group+".Get") == nil {
		t.Fatal("inferred name")
	}
	n := 0
	for _, c := range doc.Snapshot().Doc.ApiList {
		n += len(c.MethodList)
	}
	if n != 4 {
		t.Fatalf("routes: %d", n)
	}
	if m.Fiber() == nil {
		t.Fatal("Fiber")
	}
}

func TestErrorsPanicsAndStreams(t *testing.T) {
	doc := filterDoc()
	app := fiber.New()
	app.Use(recover.New(), ResponseFilter(doc))
	m := Mount(app, doc)
	m.Get("/u", apidoc.Op("U", "get").Resp(user{}), func(c *fiber.Ctx) error {
		switch c.Query("m") {
		case "err":
			return fiber.NewError(400, "bad")
		case "written":
			_ = writeUser(c)
			return errors.New("after write")
		case "panic":
			_ = writeUser(c)
			panic("boom")
		case "empty":
			return nil
		case "stream":
			return c.SendStream(strings.NewReader("stream"))
		case "noct":
			c.Response().SetBodyString("not json")
			return nil
		}
		return writeUser(c)
	})
	h := serve(app)
	want := map[string]struct {
		code int
		body string
	}{"err": {400, "bad"}, "written": {500, "after write"}, "panic": {500, "boom"}, "empty": {200, ""}, "stream": {200, "stream"}, "noct": {200, "not json"}}
	for mode, w := range want {
		if rec := adaptertest.Do(h, "GET", "/u?m="+mode, ""); rec.Code != w.code || rec.Body.String() != w.body {
			t.Errorf("%s: %d %s", mode, rec.Code, rec.Body)
		}
	}
}

// gzip 请求体按解压后的内容校验(与 c.Body 一致),handler 仍能读到。
func TestValidatorCompressedBody(t *testing.T) {
	doc := filterDoc()
	app := fiber.New()
	app.Use(RequestValidator(validate.New(doc, validate.Options{Mode: validate.Enforce})))
	Mount(app, doc).Post("/u", apidoc.Op("U", "create").Body(createReq{}), func(c *fiber.Ctx) error {
		var req createReq
		if err := c.BodyParser(&req); err != nil {
			return err
		}
		return c.SendString("hello " + req.Name)
	})
	send := func(body string) string {
		var buf bytes.Buffer
		zw := gzip.NewWriter(&buf)
		_, _ = zw.Write([]byte(body))
		_ = zw.Close()
		r := httptest.NewRequest("POST", "/u", &buf)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Content-Encoding", "gzip")
		rec := httptest.NewRecorder()
		serve(app).ServeHTTP(rec, r)
		return rec.Body.String()
	}
	if got := send(`{"name":"x"}`); got != "hello x" {
		t.Fatalf("pass: %s", got)
	}
	if got := send(`{}`); strings.Contains(got, "hello") {
		t.Fatalf("missing field must be rejected: %s", got)
	}
}

func TestHelpers(t *testing.T) {
	cases := map[string]string{"/a/:id": "/a/:id", "/a/:id<int;min(1)>/b": "/a/:id/b", "/a/:id?": "/a/:id", "/a/*": "/a/*path"}
	for in, want := range cases {
		if got := docRoute(in); got != want {
			t.Errorf("docRoute %q = %q", in, got)
		}
	}
	for _, c := range [][3]string{{"", "", "/"}, {"/api", "", "/api"}, {"/api/", "u", "/api/u"}, {"/api", "/", "/api/"}, {"", "a", "/a"}} {
		if got := joinPaths(c[0], c[1]); got != c[2] {
			t.Errorf("join %q %q = %q", c[0], c[1], got)
		}
	}
	if fiberPath("/a/*rest") != "/a/*" || funcName(nil) != "" {
		t.Error("helpers")
	}
}

// compress 排在过滤中间件的内层时,返回已经压缩,仍然要过滤到。
func TestFilterWithInnerCompress(t *testing.T) {
	doc := filterDoc()
	app := fiber.New()
	app.Use(ResponseFilter(doc), compress.New())
	Mount(app, doc).Get("/u", apidoc.Op("U", "get").Resp(user{}), func(c *fiber.Ctx) error {
		return c.JSON(user{ID: 1, Name: strings.Repeat("secret", 100)})
	})
	r := httptest.NewRequest("GET", "/u", nil)
	r.Header.Set("Accept-Encoding", "gzip")
	rec := httptest.NewRecorder()
	serve(app).ServeHTTP(rec, r)
	if rec.Body.String() != filtered || rec.Header().Get("Content-Encoding") != "" {
		t.Fatalf("%v %q", rec.Header(), rec.Body)
	}
}
