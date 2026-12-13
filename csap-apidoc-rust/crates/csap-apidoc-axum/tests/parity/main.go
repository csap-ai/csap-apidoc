// 生成 parity 测试的基准:用 Go 版跑与 examples/axum-basic 相同的应用,输出 /csap/apidoc*。
//
//	cd csap-apidoc-rust/crates/csap-apidoc-axum/tests/parity && go run .
package main

import (
	"log"
	"net/http/httptest"
	"os"
	"time"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy/yaml"
)

type Result struct {
	Code    string `json:"code" doc:"返回编码" doc_example:"0" doc_force:"true"`
	Message string `json:"message" doc:"返回的描述" doc_example:"成功" doc_force:"true"`
	Data    any    `json:"data" doc:"返回的数据" doc_force:"true"`
	Time    int64  `json:"time" doc:"服务端时间戳(毫秒)" doc_force:"true"`
}

type Page[T any] struct {
	Total int64 `json:"total" doc:"总数"`
	Rows  []T   `json:"rows" doc:"数据"`
}

type Address struct {
	City   string `json:"city" doc:"城市" doc_example:"上海"`
	Street string `json:"street" doc:"街道"`
}

type User struct {
	ID        int64     `json:"id" doc:"用户ID" doc_example:"1001"`
	Name      string    `json:"name" doc:"姓名" doc_desc:"用户的真实姓名" doc_example:"张三"`
	Age       int       `json:"age" doc:"年龄"`
	Phone     string    `json:"phone" doc:"手机号"`
	Tags      []string  `json:"tags" doc:"标签"`
	Address   *Address  `json:"address" doc:"地址"`
	CreatedAt time.Time `json:"createdAt" doc:"创建时间"`
}

type ListUserReq struct {
	Keyword string `form:"keyword" doc:"关键字" doc_desc:"按姓名模糊匹配"`
	Page    int    `form:"page" doc:"页码" doc_default:"1"`
	Size    int    `form:"size" doc:"每页条数" doc_default:"20"`
}

type GetUserReq struct {
	ID int64 `uri:"id" doc:"用户ID"`
}

type CreateUserReq struct {
	Name    string   `json:"name" binding:"required" doc:"姓名"`
	Age     int      `json:"age" doc:"年龄"`
	Phone   string   `json:"phone" doc:"手机号"`
	Address *Address `json:"address" doc:"地址"`
}

func main() {
	info := model.DefaultApiInfo()
	info.Title, info.Description = "示例接口", "csap-apidoc axum 示例"
	doc := apidoc.New(apidoc.Options{
		Info:       info,
		Strategies: []strategy.Strategy{yaml.Dir("../../../../examples/axum-basic/rules")},
		Wrapper:    &apidoc.Wrapper{Type: Result{}, Title: "公用参数", Description: "公用参数说明"},
	})
	const group = "example.UserController"
	doc.Group(apidoc.GroupInfo{Name: group, Title: "用户管理", Description: "用户的增删改查", Path: "/api/v1/users"})
	doc.Register("GET", "/api/v1/users", apidoc.Op(group, "list").Summary("用户列表").Req(ListUserReq{}).Resp(Page[User]{}), "")
	doc.Register("GET", "/api/v1/users/{id}", apidoc.Op(group, "get").Summary("查询用户").Req(GetUserReq{}).Resp(User{}), "")
	doc.Register("POST", "/api/v1/users", apidoc.Op(group, "create").Summary("新增用户").Body(CreateUserReq{}).Resp(User{}), "")

	for file, url := range map[string]string{
		"doc.json":    "/csap/apidoc",
		"parent.json": "/csap/apidoc/parent",
		"method.json": "/csap/apidoc/method?name=" + group + "&key=" + group + ".create",
	} {
		rec := httptest.NewRecorder()
		doc.Handler().ServeHTTP(rec, httptest.NewRequest("GET", url, nil))
		if rec.Code != 200 {
			log.Fatalf("%s: %d", url, rec.Code)
		}
		if err := os.WriteFile("golden/"+file, rec.Body.Bytes(), 0o644); err != nil {
			log.Fatal(err)
		}
	}
}
