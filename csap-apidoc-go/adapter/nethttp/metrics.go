package nethttp

import (
	"bufio"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/team"
)

// Metrics 接口监控:包在 ServeMux 外面,记录每个请求匹配到的路由、状态码和耗时(不读参数和内容)。
// m 为 nil(没开启监控)时直接返回 mux,没有任何额外开销。
//
//	reg := team.Register(ctx, team.Options{..., Metrics: true})
//	http.ListenAndServe(":8080", nethttpadapter.Metrics(reg.Metrics(), mux))
func Metrics(m *team.Metrics, mux *http.ServeMux) http.Handler {
	if m == nil {
		return mux
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, pattern := mux.Handler(r)
		rec := &statusWriter{ResponseWriter: w}
		start := time.Now()
		panicked := true
		defer func() {
			status := rec.status
			switch {
			case panicked:
				status = http.StatusInternalServerError
			case status == 0:
				status = http.StatusOK
			}
			m.Observe(r.Method, patternPath(pattern), status, time.Since(start))
		}()
		mux.ServeHTTP(rec, r)
		panicked = false
	})
}

// patternPath 从 "[METHOD ][HOST]/path" 取出路径;没匹配到时为空。
func patternPath(pattern string) string {
	if i := strings.IndexByte(pattern, '/'); i >= 0 {
		return pattern[i:]
	}
	return ""
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	if w.status == 0 && code >= 200 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

// Unwrap 让 http.ResponseController 找到底层的 ResponseWriter。
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *statusWriter) Flush() { _ = http.NewResponseController(w.ResponseWriter).Flush() }

func (w *statusWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	return http.NewResponseController(w.ResponseWriter).Hijack()
}
