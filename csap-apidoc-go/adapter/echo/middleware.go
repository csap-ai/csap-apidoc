package echo

import (
	"bytes"
	"log/slog"
	"mime"
	"net/http"
	"strings"

	"github.com/labstack/echo/v4"

	apidoc "github.com/csap-ai/csap-apidoc/csap-apidoc-go"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/filter"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/validate"
)

// ResponseFilter 返回字段过滤中间件:接口配置了返回规则时,按白名单裁剪 JSON 返回,
// 代码里返回了、但规则没放行的字段不输出。没有规则的接口不受影响,也不缓冲。规则热更新后下一个请求即生效。
//
//	e.Use(echoadapter.ResponseFilter(doc))
//
// 默认只裁剪 2xx 响应;可用 apidoc.Options.ShouldFilter 自定义(再按响应体细判用 ShouldFilterBody),
// 用 apidoc.Options.FilterEndpoints 按接口关闭。handler 返回 error、交给 echo.HTTPErrorHandler 写出的错误体不过滤。
// 用 e.Use 或路由组的 Use 注册(不要用 e.Pre,那时还没有匹配路由)。
func ResponseFilter(doc *apidoc.Doc) echo.MiddlewareFunc {
	return func(next echo.HandlerFunc) echo.HandlerFunc {
		return func(c echo.Context) error {
			ep := doc.Snapshot().Endpoint(c.Request().Method, docRoute(c.Path()))
			if ep == nil || ep.ResponseMask == nil {
				return next(c)
			}
			res := c.Response()
			orig := res.Writer
			bw := &bufferWriter{ResponseWriter: orig, status: http.StatusOK}
			res.Writer = bw
			done := false
			defer func() {
				res.Writer = orig
				if !done && res.Committed { // panic:丢弃缓冲,让外层的 Recover 还能写出错误响应
					res.Committed, res.Size, res.Status = false, 0, http.StatusOK
				}
			}()
			err := next(c)
			done = true
			if !res.Committed { // handler 什么都没写(例如只返回了 error):交给后续处理
				return err
			}
			mask := ep.ResponseMask
			if !doc.ShouldFilter(c.Request(), bw.status) || !doc.ShouldFilterBody(c.Request(), bw.status, bw.buf.Bytes()) {
				mask = nil
			}
			res.Size = bw.flushTo(mask)
			return err
		}
	}
}

// RequestValidator 请求参数校验中间件,模式(关闭 / 观察 / 拦截)见 validate.Options。
//
//	v := validate.New(doc, validate.Options{Mode: validate.Observe})
//	e.Use(echoadapter.RequestValidator(v))
func RequestValidator(v *validate.Validator) echo.MiddlewareFunc {
	return func(next echo.HandlerFunc) echo.HandlerFunc {
		return func(c echo.Context) error {
			param := func(name string) string {
				if s := c.Param(name); s != "" || name != "path" {
					return s
				}
				return c.Param("*")
			}
			if !v.Handle(c.Response(), c.Request(), docRoute(c.Path()), param) {
				return nil
			}
			return next(c)
		}
	}
}

// bufferWriter 缓冲业务 handler 的输出,结束后统一裁剪再写出。
type bufferWriter struct {
	http.ResponseWriter
	buf         bytes.Buffer
	status      int
	wroteHeader bool
}

func (w *bufferWriter) WriteHeader(code int) {
	if !w.wroteHeader {
		w.status = code
		w.wroteHeader = true
	}
}

func (w *bufferWriter) Write(b []byte) (int, error) {
	w.wroteHeader = true
	return w.buf.Write(b)
}

// Flush 在缓冲模式下不做事:流式输出(SSE 等)的接口不应该配置返回过滤。
func (w *bufferWriter) Flush() {}

// Unwrap 供 http.ResponseController 使用。
func (w *bufferWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// flushTo 写出缓冲的响应,mask 为 nil 时原样写出。返回写出的字节数。
func (w *bufferWriter) flushTo(mask *filter.Node) int64 {
	out := w.buf.Bytes()
	if mask != nil {
		ct, _, _ := mime.ParseMediaType(w.Header().Get("Content-Type"))
		if ct == "" && len(out) > 0 {
			ct, _, _ = mime.ParseMediaType(http.DetectContentType(out))
		}
		if ct == "application/json" || strings.HasSuffix(ct, "+json") || (ct == "text/plain" && looksJSON(out)) {
			if pruned, err := filter.Prune(out, mask); err == nil {
				out = pruned
			} else {
				slog.Warn("apidoc: response is not valid JSON, not filtered", "err", err)
			}
		}
	}
	w.Header().Del("Content-Length")
	w.ResponseWriter.WriteHeader(w.status)
	if len(out) == 0 {
		return 0
	}
	n, _ := w.ResponseWriter.Write(out)
	return int64(n)
}

// looksJSON:handler 没设 Content-Type 时,DetectContentType 对 JSON 只会给出 text/plain。
func looksJSON(b []byte) bool {
	b = bytes.TrimSpace(b)
	return len(b) > 0 && (b[0] == '{' || b[0] == '[')
}
