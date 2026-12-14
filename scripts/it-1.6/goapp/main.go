// 1.6.0 联调用的 Go 服务:文档 + 团队版注册 + 接口监控。VERSION=2 删掉返回字段 phone 和"新增订单"接口(破坏性变更)。
package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	ginadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/gin"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

type Result struct {
	Code    string `json:"code" doc:"返回编码" doc_force:"true"`
	Message string `json:"message" doc:"描述" doc_force:"true"`
	Data    any    `json:"data" doc:"数据" doc_force:"true"`
}

type OrderV1 struct {
	ID    int64  `json:"id" doc:"订单ID"`
	Owner string `json:"owner" doc:"下单人"`
	Phone string `json:"phone" doc:"手机号"`
}

type OrderV2 struct {
	ID    int64  `json:"id" doc:"订单ID"`
	Owner string `json:"owner" doc:"下单人"`
}

type GetReq struct {
	ID int64 `uri:"id" doc:"订单ID"`
}

type CreateReq struct {
	Owner string `json:"owner" doc:"下单人"`
}

func main() {
	addr := "127.0.0.1:" + os.Getenv("PORT")
	v2 := os.Getenv("VERSION") == "2"
	svc := os.Getenv("SERVICE")
	doc := apidoc.New(apidoc.Options{
		Info:    &model.ApiInfo{Title: svc, Version: os.Getenv("VERSION")},
		Wrapper: &apidoc.Wrapper{Type: Result{}},
	})
	doc.Group(apidoc.GroupInfo{Name: "it.OrderController", Title: "订单", Path: "/api/orders"})
	reg := team.Register(context.Background(), team.Options{
		URL: os.Getenv("CSAP_TEAM_URL"), Token: os.Getenv("CSAP_TEAM_TOKEN"),
		Service: svc, BaseURL: "http://" + addr, Metrics: true,
	})
	gin.SetMode(gin.ReleaseMode)
	r := gin.New()
	r.Use(ginadapter.Metrics(reg.Metrics()), gin.Recovery(), ginadapter.ResponseFilter(doc))
	g := ginadapter.Mount(r, doc)
	api := g.Group("/api/orders")
	get := func(c *gin.Context) {
		id, _ := strconv.ParseInt(c.Param("id"), 10, 64)
		if v2 {
			c.JSON(200, Result{Code: "0", Data: OrderV2{ID: id, Owner: "a"}})
		} else {
			c.JSON(200, Result{Code: "0", Data: OrderV1{ID: id, Owner: "a", Phone: "1"}})
		}
	}
	if v2 {
		api.GET("/:id", apidoc.Op("it.OrderController", "get").Summary("查询订单").Req(GetReq{}).Resp(OrderV2{}), get)
	} else {
		api.GET("/:id", apidoc.Op("it.OrderController", "get").Summary("查询订单").Req(GetReq{}).Resp(OrderV1{}), get)
		api.POST("", apidoc.Op("it.OrderController", "create").Summary("新增订单").Body(CreateReq{}).Resp(OrderV1{}),
			func(c *gin.Context) { c.JSON(200, Result{Code: "0", Data: OrderV1{ID: 9}}) })
	}
	api.GET("/secret/:id", apidoc.Op("it.OrderController", "secret").Summary("敏感查询").Req(GetReq{}).Resp(OrderV2{}),
		func(c *gin.Context) { c.JSON(200, Result{Code: "0", Data: OrderV2{ID: 1}}) })
	api.GET("/boom", apidoc.Op("it.OrderController", "boom").Summary("出错"),
		func(c *gin.Context) { c.JSON(500, Result{Code: "500"}) })
	srv := &http.Server{Addr: addr, Handler: r, ReadHeaderTimeout: 10 * time.Second}
	stop, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	done := make(chan struct{})
	go func() {
		<-stop.Done()
		_ = srv.Shutdown(context.Background())
		reg.Close()
		close(done)
	}()
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
	<-done
}
