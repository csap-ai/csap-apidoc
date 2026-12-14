package chi

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/chi/v5/middleware"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/internal/adaptertest"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// 中间件的三种装法:根路由 Use、子路由里 Use、With。
func build(where string) func(*testing.T, adaptertest.Config) http.Handler {
	return func(_ *testing.T, cfg adaptertest.Config) http.Handler {
		r := chi.NewRouter()
		var mws []func(http.Handler) http.Handler
		if cfg.Filter {
			mws = append(mws, ResponseFilter(cfg.Doc))
		}
		if cfg.Validator != nil {
			mws = append(mws, RequestValidator(cfg.Validator))
		}
		if where == "root" {
			r.Use(mws...)
		}
		register := func(api *Router) {
			for _, rt := range cfg.Routes {
				path := strings.ReplaceAll(rt.Path, ":id", "{id}")
				api.Method(rt.Method, path, rt.Op, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					body, _ := io.ReadAll(r.Body)
					rep := rt.Handler(adaptertest.Ctx{Param: func(n string) string { return chi.URLParam(r, n) }, Query: r.URL.Query().Get, Body: body})
					if rep.ContentType != "" {
						w.Header().Set("Content-Type", rep.ContentType)
					}
					w.WriteHeader(rep.Status)
					_, _ = io.WriteString(w, rep.Body)
				}))
			}
		}
		m := Mount(r, cfg.Doc)
		switch where {
		case "with":
			register(m.With(mws...).Route("/api", nil))
		default:
			m.Route("/api", func(api *Router) {
				if where == "sub" {
					api.Use(mws...)
				}
				register(api)
			})
		}
		if cfg.Undeclared {
			r.Delete("/raw/{id:[0-9]+}", func(http.ResponseWriter, *http.Request) {})
		}
		if cfg.Devtools != nil {
			MountDevtools(r, cfg.Devtools)
		}
		return r
	}
}

func TestConformance(t *testing.T) {
	for _, where := range []string{"root", "sub"} {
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

func filterDoc() *apidoc.Doc {
	return apidoc.New(apidoc.Options{Strategies: []strategy.Strategy{strategy.NewMemory(strategy.Rules{
		"U.get":  {Response: map[string]strategy.FieldRule{"id": {Include: model.Bool(true)}}},
		"U.list": {Response: map[string]strategy.FieldRule{"id": {Include: model.Bool(true)}}},
	})}})
}

func writeUser(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	_, _ = io.WriteString(w, `{"id":1,"name":"secret"}`)
}

const filtered = `{"id":1}`

// 各种写法的路由都要过滤到:Route 里的 "/"、With、Group、Wrap、尾斜杠、正则参数、改写路径的中间件。
func TestRoutingVariants(t *testing.T) {
	for _, strip := range []string{"", "before", "after"} {
		t.Run("strip="+strip, func(t *testing.T) {
			doc := filterDoc()
			r := chi.NewRouter()
			if strip == "before" {
				r.Use(middleware.StripSlashes)
			}
			r.Use(ResponseFilter(doc), RequestValidator(validate.New(doc, validate.Options{Mode: validate.Enforce})))
			if strip == "after" {
				r.Use(middleware.StripSlashes)
			}
			m := Mount(r, doc)
			op := func() *apidoc.Operation { return apidoc.Op("U", "get").Req(getReq{}).Resp(user{}) }
			m.Route("/a/{org}", func(a *Router) {
				a.Route("/users", func(u *Router) {
					u.Get("/", apidoc.Op("U", "list").Resp(user{}), writeUser)
					u.Group(func(g *Router) { g.Get("/{id:[0-9]+}", op(), writeUser) })
				})
			})
			sub := chi.NewRouter()
			r.Mount("/sub", sub)
			m.Wrap(sub, "/sub").With(middleware.NoCache).Get("/{id}", op(), writeUser)
			m.Get("/slash/", apidoc.Op("U", "list").Resp(user{}), writeUser)

			paths := []string{"/a/x/users", "/a/x/users/5", "/sub/5"}
			if strip == "" {
				paths = append(paths, "/a/x/users/", "/slash/")
			} else {
				paths = append(paths, "/a/x/users/5/")
			}
			for _, p := range paths {
				if rec := adaptertest.Do(r, "GET", p, ""); rec.Code != 200 || rec.Body.String() != filtered {
					t.Errorf("%s: %d %s", p, rec.Code, rec.Body)
				}
			}
			if rec := adaptertest.Do(r, "GET", "/sub/abc", ""); rec.Body.String() != "{}" /* 校验失败体也按返回规则裁剪,与 gin 一致 */ {
				t.Errorf("path param via mounted router: %s", rec.Body)
			}
			if m := doc.Snapshot().Endpoint("GET", "/a/{org}/users/{id}"); m == nil {
				t.Error("regex should be stripped in doc")
			}
			n := 0
			for _, c := range doc.Snapshot().Doc.ApiList {
				n += len(c.MethodList)
			}
			if n != 4 {
				t.Errorf("declared routes must not be duplicated: %d", n)
			}
		})
	}
}

type userCtl struct{}

func (userCtl) Get(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) }

func TestNamesWildcardHeadAndPanic(t *testing.T) {
	doc := filterDoc()
	r := chi.NewRouter()
	r.Use(middleware.Recoverer, middleware.GetHead, ResponseFilter(doc))
	m := Mount(r, doc)
	m.Route("/v1", func(v *Router) {
		v.Put("/users/{id}", nil, userCtl{}.Get).Patch("/users/{id}", apidoc.Op("P", "patch"), userCtl{}.Get)
		v.Delete("/files/*", apidoc.Op("F", "delete"), userCtl{}.Get)
		v.Post("/users", apidoc.Op("P", "post"), userCtl{}.Get)
	})
	r.Get("/undeclared", userCtl{}.Get)
	r.HandleFunc("/any", userCtl{}.Get)
	m.Get("/u", apidoc.Op("U", "get").Resp(user{}), writeUser)
	m.Get("/panic", apidoc.Op("U", "list").Resp(user{}), func(w http.ResponseWriter, r *http.Request) {
		writeUser(w, r)
		panic(http.ErrNotSupported)
	})

	snap := doc.Snapshot()
	group := "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/chi.userCtl"
	if x := snap.Method(group, group+".Get"); x == nil {
		t.Fatal("inferred name")
	}
	if f := snap.Method("F", "F.delete"); f == nil || f.ApiPath[0] != "/v1/files/{path}" {
		t.Fatalf("wildcard: %+v", f)
	}
	if snap.Endpoint("GET", "/undeclared") == nil || snap.Endpoint("GET", "/any") == nil || snap.Endpoint("POST", "/any") != nil {
		t.Fatal("undeclared")
	}
	if rec := adaptertest.Do(r, "HEAD", "/u", ""); rec.Code != 200 || strings.Contains(rec.Body.String(), "secret") {
		t.Fatalf("head: %d %s", rec.Code, rec.Body)
	}
	if rec := adaptertest.Do(r, "GET", "/panic", ""); rec.Code != 500 || strings.Contains(rec.Body.String(), "secret") {
		t.Fatalf("panic: %d %s", rec.Code, rec.Body)
	}
	if rec := adaptertest.Do(r, "GET", "/nope", ""); rec.Code != 404 {
		t.Fatalf("404: %d", rec.Code)
	}
	if m.Chi() == nil {
		t.Fatal("Chi")
	}
}

func TestHelpers(t *testing.T) {
	cases := map[string]string{"/a/{id}": "/a/{id}", "/a/{id:\\d{2}}/b": "/a/{id}/b", "/a/*": "/a/*path"}
	for in, want := range cases {
		if got := docRoute(in); got != want {
			t.Errorf("docRoute %q = %q", in, got)
		}
	}
	for _, c := range [][3]string{{"", "", "/"}, {"/", "/a", "/a"}, {"/api", "/", "/api"}, {"/api/", "/u/", "/api/u/"}} {
		if got := joinPaths(c[0], c[1]); got != c[2] {
			t.Errorf("join %q %q = %q", c[0], c[1], got)
		}
	}
	if chiPath("/x/:id/*rest") != "/x/{id}/*" || handlerName(http.NotFoundHandler()) == "" || handlerName(&chi.Mux{}) != "" {
		t.Error("helpers")
	}
}

// 根路由 Use 时没有规则的接口仍要能 Hijack(WebSocket)和 Flush(SSE)。
func TestHijackAndFlushPassThrough(t *testing.T) {
	r := chi.NewRouter()
	r.Use(ResponseFilter(filterDoc()))
	r.Get("/ws", func(w http.ResponseWriter, _ *http.Request) {
		conn, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		_, _ = buf.WriteString("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
		_ = buf.Flush()
	})
	r.Get("/sse", func(w http.ResponseWriter, _ *http.Request) {
		_, _ = io.WriteString(w, "data: 1\n\n")
		w.(http.Flusher).Flush()
	})
	srv := httptest.NewServer(r)
	defer srv.Close()
	for p, want := range map[string]string{"/ws": "ok", "/sse": "data: 1\n\n"} {
		res, err := http.Get(srv.URL + p)
		if err != nil {
			t.Fatal(err)
		}
		b, _ := io.ReadAll(res.Body)
		_ = res.Body.Close()
		if string(b) != want {
			t.Fatalf("%s: %q", p, b)
		}
	}
}
