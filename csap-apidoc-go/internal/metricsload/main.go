// 接口监控验收用的示例服务(见 scripts/metrics-acceptance/run.py),路由与耗时分布和 Java 版的 LoadApp 一致。
//
//	PORT=8080 CSAP_TEAM_URL=... CSAP_TEAM_TOKEN=... CSAP_TEAM_SERVICE=accept-go METRICS=true go run ./internal/metricsload
package main

import (
	"context"
	"errors"
	"log"
	"net/http"
	"os"
	"os/signal"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gin-gonic/gin"

	ginadapter "github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/gin"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

func main() {
	addr := "127.0.0.1:" + os.Getenv("PORT")
	reg := team.Register(context.Background(), team.Options{
		URL: os.Getenv("CSAP_TEAM_URL"), Token: os.Getenv("CSAP_TEAM_TOKEN"),
		Service: os.Getenv("CSAP_TEAM_SERVICE"), BaseURL: "http://" + addr, Metrics: os.Getenv("METRICS") == "true",
	})
	gin.SetMode(gin.ReleaseMode)
	r := gin.New()
	r.Use(ginadapter.Metrics(reg.Metrics()), gin.Recovery())
	var seq atomic.Int64
	done := make(chan struct{})
	r.GET("/accept/mix/:id", func(c *gin.Context) {
		switch n := (seq.Add(1) - 1) % 100; {
		case n < 90:
			time.Sleep(200 * time.Millisecond)
		case n < 98:
			time.Sleep(600 * time.Millisecond)
		default:
			time.Sleep(1600 * time.Millisecond)
		}
		c.String(http.StatusOK, "ok")
	})
	fail := func(status int) gin.HandlerFunc {
		return func(c *gin.Context) {
			time.Sleep(400 * time.Millisecond)
			c.String(status, "no")
		}
	}
	r.GET("/accept/fail500", fail(http.StatusInternalServerError))
	r.GET("/accept/fail400", fail(http.StatusBadRequest))
	r.GET("/accept/fast", func(c *gin.Context) { c.String(http.StatusOK, "ok") })
	srv := &http.Server{Addr: addr, Handler: r, ReadHeaderTimeout: 10 * time.Second}
	stop, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	go func() {
		<-stop.Done()
		_ = srv.Shutdown(context.Background())
		reg.Close() // 补发还没上报的监控数据,再注销
		close(done)
	}()
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
	<-done
}
