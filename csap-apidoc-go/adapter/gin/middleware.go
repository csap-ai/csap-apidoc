package gin

import (
	"bytes"
	"log/slog"
	"mime"
	"net/http"
	"strings"

	"github.com/gin-gonic/gin"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/filter"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// ResponseFilter 返回字段过滤中间件:接口配置了返回规则时,按白名单裁剪 JSON 返回,
// 代码里返回了、但规则没放行的字段不输出。没有规则的接口不受影响,也不缓冲。
//
//	r.Use(ginadapter.ResponseFilter(doc))
//
// 默认只裁剪 2xx 响应,4xx/5xx 的错误体原样输出;可用 apidoc.Options.ShouldFilter 自定义(再按响应体细判用 ShouldFilterBody),
// 用 apidoc.Options.FilterEndpoints 按接口关闭。规则热更新后,下一个请求即按新规则过滤。
func ResponseFilter(doc *apidoc.Doc) gin.HandlerFunc {
	return func(c *gin.Context) {
		ep := doc.Snapshot().Endpoint(c.Request.Method, c.FullPath())
		if ep == nil || ep.ResponseMask == nil {
			c.Next()
			return
		}
		bw := &bufferWriter{ResponseWriter: c.Writer, status: http.StatusOK}
		c.Writer = bw
		done := false
		defer func() {
			// handler panic 时换回真正的 Writer 再让 panic 继续往外走(不 recover,保留原始堆栈),
			// 这样装在前面的 gin.Recovery() 写的 500 能真正发出去,而不是写进缓冲后丢掉(以前会变成 200 空内容)。
			if !done {
				c.Writer = bw.ResponseWriter
			}
		}()
		c.Next()
		done = true
		c.Writer = bw.ResponseWriter
		mask := ep.ResponseMask
		if !doc.ShouldFilter(c.Request, bw.status) || !doc.ShouldFilterBody(c.Request, bw.status, bw.buf.Bytes()) {
			mask = nil
		}
		bw.flushTo(mask)
	}
}

// RequestValidator 请求参数校验中间件,模式(关闭 / 观察 / 拦截)见 validate.Options。
//
//	v := validate.New(doc, validate.Options{Mode: validate.Observe})
//	r.Use(ginadapter.RequestValidator(v))
func RequestValidator(v *validate.Validator) gin.HandlerFunc {
	return func(c *gin.Context) {
		if !v.Handle(c.Writer, c.Request, c.FullPath(), c.Param) {
			c.Abort()
			return
		}
		c.Next()
	}
}

// bufferWriter 缓冲业务 handler 的输出,结束后统一裁剪再写出。
type bufferWriter struct {
	gin.ResponseWriter
	buf         bytes.Buffer
	status      int
	wroteHeader bool
}

func (w *bufferWriter) WriteHeader(code int) {
	if code > 0 && !w.wroteHeader {
		w.status = code
	}
}

func (w *bufferWriter) WriteHeaderNow() { w.wroteHeader = true }

func (w *bufferWriter) Write(b []byte) (int, error) {
	w.wroteHeader = true
	return w.buf.Write(b)
}

func (w *bufferWriter) WriteString(s string) (int, error) {
	w.wroteHeader = true
	return w.buf.WriteString(s)
}

func (w *bufferWriter) Status() int   { return w.status }
func (w *bufferWriter) Size() int     { return w.buf.Len() }
func (w *bufferWriter) Written() bool { return w.wroteHeader }

// Flush 在缓冲模式下不做事:流式输出(SSE 等)的接口不应该配置返回过滤。
func (w *bufferWriter) Flush() {}

// flushTo 写出缓冲的响应,mask 为 nil 时原样写出。
func (w *bufferWriter) flushTo(mask *filter.Node) {
	out := w.buf.Bytes()
	ct, _, _ := mime.ParseMediaType(w.Header().Get("Content-Type"))
	if ct == "" && len(out) > 0 {
		ct, _, _ = mime.ParseMediaType(http.DetectContentType(out))
	}
	if mask != nil && (ct == "application/json" || strings.HasSuffix(ct, "+json") || (ct == "text/plain" && looksJSON(out))) {
		if pruned, err := filter.Prune(out, mask); err == nil {
			out = pruned
		} else {
			slog.Warn("apidoc: response is not valid JSON, not filtered", "err", err)
		}
	}
	if w.Header().Get("Content-Length") != "" {
		w.Header().Del("Content-Length")
	}
	if !w.wroteHeader && len(out) == 0 {
		// handler 什么都没写:只透传状态码
		w.ResponseWriter.WriteHeader(w.status)
		w.ResponseWriter.WriteHeaderNow()
		return
	}
	w.ResponseWriter.WriteHeader(w.status)
	_, _ = w.ResponseWriter.Write(out)
}

// looksJSON:handler 没设 Content-Type 时,DetectContentType 对 JSON 只会给出 text/plain。
func looksJSON(b []byte) bool {
	b = bytes.TrimSpace(b)
	return len(b) > 0 && (b[0] == '{' || b[0] == '[')
}
