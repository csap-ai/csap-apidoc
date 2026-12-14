// Package adaptertest 是各框架适配器共用的一致性测试:同一组路由、规则和请求,每个框架都要得到同样的结果。
// 适配器的测试提供一个 Factory,把这里的路由装到自己的框架上,再调用 Run。
package adaptertest

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/devtools"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/filter"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// Ctx 是与框架无关的请求视图。
type Ctx struct {
	Param func(name string) string
	Query func(name string) string
	Body  []byte // 用框架自己的方式读到的请求体(校验之后)
}

// Reply 是业务 handler 的返回。ContentType 为空表示不设置。
type Reply struct {
	Status      int
	ContentType string
	Body        string
}

// Route 是一条要注册的路由。Path 用 :name 写法,相对 /api 分组。
type Route struct {
	Method  string
	Path    string
	Op      *apidoc.Operation
	Handler func(Ctx) Reply
}

// Config 描述要搭出来的应用:过滤、校验中间件(Validator 为 nil 时不装),Mount 文档接口,
// 在 /api 分组下注册 Routes,Devtools 非 nil 时挂后台。
type Config struct {
	Doc       *apidoc.Doc
	Validator *validate.Validator
	Filter    bool
	Devtools  *devtools.Devtools
	Routes    []Route
	// Undeclared 为 true 时用框架原生方式注册 DELETE /raw/:id(没有文档声明)。
	Undeclared bool
}

// Harness 是一个框架(或它的一种用法)。
type Harness struct {
	Build func(t *testing.T, cfg Config) http.Handler
	// NoUndeclared:框架列不出路由(net/http)。
	NoUndeclared bool
}

type result struct {
	Code    string `json:"code" doc_force:"true"`
	Message string `json:"message" doc_force:"true"`
	Data    any    `json:"data" doc_force:"true"`
	Success bool   `json:"success"`
}

type user struct {
	ID       int64  `json:"id"`
	Name     string `json:"name"`
	Password string `json:"password"`
}

type getReq struct {
	ID int64 `in:"path" uri:"id" json:"id" doc:"ID"`
}

type createReq struct {
	Name string `json:"name"`
}

const (
	jsonType = "application/json"
	full     = `{"code":"0","message":"m","data":{"id":1,"name":"a","password":"p"},"success":true}`
	filtered = `{"code":"0","message":"m","data":{"id":1}}`
	rawFail  = `{"code":"0","message":"m","data":{"id":1,"name":"a","password":"p"},"success":false}`
)

func rules() strategy.Rules {
	return strategy.Rules{
		"U.get": {Response: map[string]strategy.FieldRule{
			"data.id":   {Include: model.Bool(true)},
			"data.name": {Include: model.Bool(true)},
		}},
		"U.create": {Request: map[string]strategy.FieldRule{
			"request.name": {Required: model.Bool(true), Validate: []strategy.ValidateRule{{Type: "NotEmpty", Code: "1001", Message: "名称不能为空"}}},
		}},
		"U.noct": {Response: map[string]strategy.FieldRule{"a": {Include: model.Bool(true)}}},
	}
}

func routes() []Route {
	return []Route{
		{http.MethodGet, "/users/:id", apidoc.Op("U", "get").Req(getReq{}).Resp(user{}), func(c Ctx) Reply {
			b, _ := json.Marshal(result{Code: "0", Message: "成功", Success: true, Data: user{ID: 1, Name: c.Param("id"), Password: "secret"}})
			return Reply{http.StatusCreated, jsonType, string(b)}
		}},
		{http.MethodPost, "/users", apidoc.Op("U", "create").Body(createReq{}), func(c Ctx) Reply {
			var req createReq
			_ = json.Unmarshal(c.Body, &req)
			return Reply{200, jsonType, `{"name":"` + req.Name + `","extra":1}`}
		}},
		{http.MethodGet, "/noct", apidoc.Op("U", "noct").NoWrap().Resp(map[string]int{}), func(Ctx) Reply {
			return Reply{200, "", `{"a":1,"b":2}`}
		}},
		{http.MethodGet, "/raw", nil, func(Ctx) Reply { return Reply{200, "text/plain", "not json"} }},
	}
}

// Do 发一个请求。
func Do(h http.Handler, method, url, body string) *httptest.ResponseRecorder {
	var rd io.Reader
	if body != "" {
		rd = strings.NewReader(body)
	}
	r := httptest.NewRequest(method, url, rd)
	if body != "" {
		r.Header.Set("Content-Type", jsonType)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, r)
	return rec
}

func setup(t *testing.T, h Harness, mode validate.Mode) (http.Handler, *strategy.Memory, *apidoc.Doc) {
	t.Helper()
	mem := strategy.NewMemory(rules())
	doc := apidoc.New(apidoc.Options{Strategies: []strategy.Strategy{mem}, Wrapper: &apidoc.Wrapper{Type: result{}}})
	app := h.Build(t, Config{Doc: doc, Filter: true, Validator: validate.New(doc, validate.Options{Mode: mode}),
		Devtools: devtools.MustNew(doc, devtools.Options{Auth: devtools.AllowAll}), Routes: routes(), Undeclared: !h.NoUndeclared})
	return app, mem, doc
}

// Run 跑全部一致性场景。
func Run(t *testing.T, h Harness) {
	t.Run("ResponseFilter", func(t *testing.T) { testFilter(t, h) })
	t.Run("RequestValidator", func(t *testing.T) { testValidator(t, h) })
	t.Run("StatusAndOverrides", func(t *testing.T) { testOverrides(t, h) })
	t.Run("FilterBody", func(t *testing.T) { testFilterBody(t, h) })
	t.Run("DocAndDevtools", func(t *testing.T) { testDoc(t, h) })
	t.Run("MockAndSchemaImport", func(t *testing.T) { testMock(t, h) })
	t.Run("Hidden", func(t *testing.T) { testHidden(t, h) })
}

// 接口级和分组级隐藏:只是不进文档,返回过滤和请求校验照常。
func testHidden(t *testing.T, h Harness) {
	rule := strategy.MethodRules{
		Request: map[string]strategy.FieldRule{
			"request.name": {Validate: []strategy.ValidateRule{{Type: "NotEmpty", Code: "1001", Message: "名称不能为空"}}},
		},
		Response: map[string]strategy.FieldRule{"data.id": {Include: model.Bool(true)}},
	}
	doc := apidoc.New(apidoc.Options{
		Strategies: []strategy.Strategy{strategy.NewMemory(strategy.Rules{"H.op": rule, "G.op": rule})},
		Wrapper:    &apidoc.Wrapper{Type: result{}},
		Mock:       apidoc.MockOptions{Enabled: true},
	})
	doc.Group(apidoc.GroupInfo{Name: "G", Hidden: true})
	reply := func(Ctx) Reply { return Reply{200, jsonType, full} }
	app := h.Build(t, Config{Doc: doc, Filter: true, Validator: validate.New(doc, validate.Options{Mode: validate.Enforce}),
		Devtools: devtools.MustNew(doc, devtools.Options{Auth: devtools.AllowAll}), Routes: []Route{
			{http.MethodPost, "/op-hidden", apidoc.Op("H", "op").Body(createReq{}).Resp(user{}).Hidden(), reply},
			{http.MethodPost, "/group-hidden", apidoc.Op("G", "op").Body(createReq{}).Resp(user{}), reply},
		}})
	for _, p := range []string{"/api/op-hidden", "/api/group-hidden"} {
		if got := Do(app, "POST", p, `{"name":"a"}`).Body.String(); got != filtered {
			t.Fatalf("%s filter: %s", p, got)
		}
		if got := Do(app, "POST", p, `{"name":""}`).Body.String(); !strings.Contains(got, `"code":"1001"`) {
			t.Fatalf("%s validate: %s", p, got)
		}
		if rec := Do(app, "POST", "/csap/mock"+p, ""); rec.Code != 404 {
			t.Fatalf("%s mock: %d", p, rec.Code)
		}
	}
	for _, p := range []string{"/csap/apidoc", "/csap/apidoc/parent", "/csap/openapi.json", "/csap/openapi/postman",
		"/csap/schema.json", "/csap/yaml/scannerApi"} {
		rec := Do(app, "GET", p, "")
		if rec.Code != 200 || strings.Contains(rec.Body.String(), "-hidden") {
			t.Fatalf("%s leaks hidden endpoint: %d %s", p, rec.Code, rec.Body.String())
		}
	}
}

func testFilter(t *testing.T, h Harness) {
	app, mem, doc := setup(t, h, validate.Off)
	rec := Do(app, "GET", "/api/users/7", "")
	body := rec.Body.String()
	if rec.Code != http.StatusCreated || strings.Contains(body, "secret") || strings.Contains(body, "success") ||
		!strings.Contains(body, `"name":"7"`) || !strings.Contains(body, `"code":"0"`) {
		t.Fatalf("%d %s", rec.Code, body)
	}
	if got := Do(app, "GET", "/api/noct", "").Body.String(); strings.Contains(got, `"b"`) || !strings.Contains(got, `"a":1`) {
		t.Fatalf("no content-type: %s", got)
	}
	if got := Do(app, "GET", "/api/raw", "").Body.String(); got != "not json" {
		t.Fatalf("raw: %s", got)
	}
	// 规则热更新
	_, _ = mem.Save(context.Background(), "U.get", strategy.MethodRules{Response: map[string]strategy.FieldRule{"data.id": {Include: model.Bool(true)}}}, "test")
	_ = doc.Refresh(context.Background())
	if got := Do(app, "GET", "/api/users/7", "").Body.String(); got != `{"code":"0","message":"成功","data":{"id":1}}` {
		t.Fatalf("after reload: %s", got)
	}
}

func testValidator(t *testing.T, h Harness) {
	app, _, _ := setup(t, h, validate.Enforce)
	rec := Do(app, "POST", "/api/users", `{"name":""}`)
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"code":"1001"`) || strings.Contains(rec.Body.String(), "extra") {
		t.Fatalf("enforce: %d %s", rec.Code, rec.Body.String())
	}
	if got := Do(app, "POST", "/api/users", `{"name":"ok"}`).Body.String(); got != `{"name":"ok","extra":1}` {
		t.Fatalf("pass (body must stay readable): %s", got)
	}
	if got := Do(app, "GET", "/api/users/abc", "").Body.String(); !strings.Contains(got, "数据格式错误") {
		t.Fatalf("path type: %s", got)
	}
	app, _, _ = setup(t, h, validate.Observe)
	if got := Do(app, "POST", "/api/users", `{"name":""}`).Body.String(); got != `{"name":"","extra":1}` {
		t.Fatalf("observe should pass: %s", got)
	}
}

func filterApp(t *testing.T, h Harness, opts apidoc.Options) http.Handler {
	opts.Strategies = []strategy.Strategy{strategy.NewMemory(strategy.Rules{
		"U.get": {Response: map[string]strategy.FieldRule{"data.id": {Include: model.Bool(true)}}},
	})}
	opts.Wrapper = &apidoc.Wrapper{Type: result{}}
	return h.Build(t, Config{Doc: apidoc.New(opts), Filter: true, Routes: []Route{
		{http.MethodGet, "/users/:id", apidoc.Op("U", "get").Resp(user{}), func(c Ctx) Reply {
			status := 200
			if c.Query("fail") != "" {
				status = 500
			}
			return Reply{status, jsonType, fmt.Sprintf(`{"code":"0","message":"m","data":{"id":1,"name":"a","password":"p"},"success":%v}`, c.Query("biz") == "")}
		}},
	}})
}

// 默认只裁剪 2xx;错误体原样输出。ShouldFilter 可自定义,FilterEndpoints 可按接口关闭。
func testOverrides(t *testing.T, h Harness) {
	app := filterApp(t, h, apidoc.Options{})
	if got := Do(app, "GET", "/api/users/1", "").Body.String(); got != filtered {
		t.Fatalf("2xx: %s", got)
	}
	rec := Do(app, "GET", "/api/users/1?fail=1", "")
	if rec.Code != 500 || rec.Body.String() != full {
		t.Fatalf("5xx must not be filtered: %d %s", rec.Code, rec.Body.String())
	}
	app = filterApp(t, h, apidoc.Options{ShouldFilter: func(r *http.Request, _ int) bool { return r.URL.Query().Get("raw") == "" }})
	if got := Do(app, "GET", "/api/users/1?raw=1", "").Body.String(); got != full {
		t.Fatalf("custom ShouldFilter false: %s", got)
	}
	if got := Do(app, "GET", "/api/users/1?fail=1", "").Body.String(); got != filtered {
		t.Fatalf("custom ShouldFilter true on 5xx: %s", got)
	}
	app = filterApp(t, h, apidoc.Options{FilterEndpoints: map[string]filter.Mode{"U.get": filter.ModeOff}})
	if got := Do(app, "GET", "/api/users/1", "").Body.String(); got != full {
		t.Fatalf("endpoint off: %s", got)
	}
}

// 业务失败也返回 200:ShouldFilterBody 按响应体判断;与 ShouldFilter 组合时先粗筛再细判。
func testFilterBody(t *testing.T, h Harness) {
	app := filterApp(t, h, apidoc.Options{})
	if got := Do(app, "GET", "/api/users/1?biz=1", "").Body.String(); got != filtered {
		t.Fatalf("no hook: %s", got)
	}
	app = filterApp(t, h, apidoc.Options{ShouldFilterBody: apidoc.SuccessField("success", true)})
	if got := Do(app, "GET", "/api/users/1", "").Body.String(); got != filtered {
		t.Fatalf("success body should be filtered: %s", got)
	}
	if got := Do(app, "GET", "/api/users/1?biz=1", "").Body.String(); got != rawFail {
		t.Fatalf("business failure must pass through: %s", got)
	}
	var gotStatus int
	var gotBody string
	app = filterApp(t, h, apidoc.Options{ShouldFilterBody: func(_ *http.Request, status int, body []byte) bool {
		gotStatus, gotBody = status, string(body)
		return false
	}})
	if got := Do(app, "GET", "/api/users/1", "").Body.String(); got != full || gotStatus != 200 || gotBody != full {
		t.Fatalf("custom hook: %s %d %s", got, gotStatus, gotBody)
	}
	called := false
	app = filterApp(t, h, apidoc.Options{
		ShouldFilter:     func(*http.Request, int) bool { return false },
		ShouldFilterBody: func(*http.Request, int, []byte) bool { called = true; return true },
	})
	if got := Do(app, "GET", "/api/users/1", "").Body.String(); got != full || called {
		t.Fatalf("ShouldFilter false: %s called=%v", got, called)
	}
}

func testDoc(t *testing.T, h Harness) {
	app, mem, doc := setup(t, h, validate.Off)
	for _, p := range []string{"/csap/apidoc", "/csap/apidoc/parent", "/csap/openapi.json", "/csap/openapi/postman",
		"/csap/schema.json", "/csap-api.html", "/favicon.ico", "/csap/apidoc/U?key=U.get", "/csap/apidoc/method?name=U&key=U.get"} {
		if rec := Do(app, "GET", p, ""); rec.Code != 200 || rec.Body.Len() == 0 {
			t.Fatalf("%s: %d", p, rec.Code)
		}
	}
	snap := doc.Snapshot()
	m := snap.Method("U", "U.get")
	if m == nil || m.ApiPath[0] != "/api/users/{id}" || m.Request[0].Parameters[0].ParamType != "PATH" {
		t.Fatalf("doc: %+v", m)
	}
	if c := snap.Method("U", "U.create"); c == nil || c.Methods[0] != "POST" || c.ApiPath[0] != "/api/users" {
		t.Fatalf("create: %+v", c)
	}
	var all []string
	for _, c := range snap.Doc.ApiList {
		for _, mm := range c.MethodList {
			all = append(all, mm.Methods[0]+" "+mm.ApiPath[0])
		}
	}
	want := 4 // 声明的路由
	if !h.NoUndeclared {
		want = 5
		if !strings.Contains(strings.Join(all, ","), "DELETE /raw/{id}") {
			t.Fatalf("undeclared route should be collected: %v", all)
		}
	}
	if len(all) != want { // 文档、后台接口和 HEAD 路由都不该出现,声明的路由不该重复
		t.Fatalf("routes: %v", all)
	}

	rec := Do(app, "POST", "/csap/yaml/addResponseParam",
		`{"className":"U","methodName":"get","returnType":{"fields":[{"name":"data","parameters":[{"name":"id"}]}]}}`)
	if !strings.Contains(rec.Body.String(), `"success":true`) {
		t.Fatalf("devtools: %s", rec.Body.String())
	}
	if body := Do(app, "GET", "/api/users/7", "").Body.String(); strings.Contains(body, `"name"`) || !strings.Contains(body, `"id":1`) {
		t.Fatalf("after devtools: %s", body)
	}
	if hist, _ := mem.History(context.Background(), "U.get", 0); len(hist) != 1 {
		t.Fatalf("history: %d", len(hist))
	}
	for _, p := range []string{"/devtools-ui", "/devtools-ui/api", "/csap/yaml/scannerApi"} {
		if rec := Do(app, "GET", p, ""); rec.Code != 200 {
			t.Fatalf("%s: %d", p, rec.Code)
		}
	}
	html := Do(app, "GET", "/devtools-ui", "").Body.String()
	i := strings.Index(html, "/csap-ui/assets2/")
	if i < 0 {
		t.Fatal("no devtools asset in html")
	}
	asset := html[i : i+strings.IndexByte(html[i:], '"')]
	if rec := Do(app, "GET", asset, ""); rec.Code != 200 {
		t.Fatalf("asset %s: %d", asset, rec.Code)
	}
}

// 开启 Mock 后 /csap/mock/ 任意方法可用;Schema 导入开启时才注册 POST /csap/schema/import。
func testMock(t *testing.T, h Harness) {
	mem := strategy.NewMemory(nil)
	doc := apidoc.New(apidoc.Options{Mock: apidoc.MockOptions{Enabled: true}, Schema: apidoc.SchemaOptions{ImportEnabled: true, Store: mem},
		Strategies: []strategy.Strategy{mem}})
	app := h.Build(t, Config{Doc: doc, Routes: []Route{
		{http.MethodPost, "/items", apidoc.Op("demo.Item", "create").Resp(user{}), func(Ctx) Reply { return Reply{Status: 204} }},
	}})
	if rec := Do(app, "POST", "/csap/mock/api/items", ""); rec.Code != 200 || rec.Header().Get("X-CSAP-Mock") != "1" {
		t.Fatalf("%d %v", rec.Code, rec.Header())
	}
	if rec := Do(app, "GET", "/csap/mock-status", ""); rec.Code != 200 {
		t.Fatalf("%d", rec.Code)
	}
	rec := Do(app, "POST", "/csap/schema/import", `{"key":"demo.Item.create","kind":"response","schema":{"properties":{"id":{"description":"编号"}}}}`)
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"matched":1`) {
		t.Fatalf("%d %s", rec.Code, rec.Body.String())
	}
	// 默认关闭时没有这些路由
	off := h.Build(t, Config{Doc: apidoc.New(apidoc.Options{})})
	if rec := Do(off, "POST", "/csap/mock/api/items", ""); rec.Code != 404 {
		t.Fatalf("%d", rec.Code)
	}
}
