module github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/fiber

go 1.22

require (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go v1.6.0
	github.com/gofiber/fiber/v2 v2.52.16
)

require (
	github.com/andybalholm/brotli v1.1.0 // indirect
	github.com/google/uuid v1.6.0 // indirect
	github.com/klauspost/compress v1.17.9 // indirect
	github.com/mattn/go-colorable v0.1.13 // indirect
	github.com/mattn/go-isatty v0.0.20 // indirect
	github.com/mattn/go-runewidth v0.0.16 // indirect
	github.com/rivo/uniseg v0.2.0 // indirect
	github.com/valyala/bytebufferpool v1.0.0 // indirect
	github.com/valyala/fasthttp v1.51.0 // indirect
	github.com/valyala/tcplisten v1.0.0 // indirect
	golang.org/x/sys v0.28.0 // indirect
	gopkg.in/yaml.v3 v3.0.1 // indirect
)

// 仓库内开发用;发布时本模块与根模块打同一个版本号的 tag,replace 对使用方不生效。
replace github.com/csap-ai/csap-apidoc/csap-apidoc-go => ../..
