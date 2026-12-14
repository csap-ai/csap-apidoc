// Package metricstest 给各适配器的接口监控测试用:起一个假的团队版,收集上报的数据。
package metricstest

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Stat 是一个接口收到的合计。
type Stat struct{ Count, S4xx, S5xx int64 }

// Collect 开启监控,运行 run(里面发请求),关闭后返回按 "METHOD path" 汇总的上报数据。
func Collect(t *testing.T, run func(m *team.Metrics)) map[string]Stat {
	t.Helper()
	var mu sync.Mutex
	out := map[string]Stat{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if r.URL.Path == "/api/open/v1/metrics" {
			var req struct {
				Windows []struct {
					Endpoints []struct {
						Method, Path      string
						Count, S4xx, S5xx int64
					}
				}
			}
			if err := json.Unmarshal(body, &req); err != nil {
				t.Errorf("上报请求体: %v", err)
			}
			mu.Lock()
			defer mu.Unlock()
			for _, win := range req.Windows {
				for _, e := range win.Endpoints {
					k := fmt.Sprintf("%s %s", e.Method, e.Path)
					s := out[k]
					out[k] = Stat{s.Count + e.Count, s.S4xx + e.S4xx, s.S5xx + e.S5xx}
				}
			}
		}
		_, _ = io.WriteString(w, `{}`)
	}))
	defer srv.Close()
	reg := team.Register(context.Background(), team.Options{URL: srv.URL, Token: "t", BaseURL: "http://127.0.0.1:1", Metrics: true})
	run(reg.Metrics())
	reg.Close()
	mu.Lock()
	defer mu.Unlock()
	return out
}
