module github.com/csap-ai/csap-apidoc/csap-apidoc-go/examples/echo-basic

go 1.22

require (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go v1.6.0
	github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/echo v1.6.0
	github.com/labstack/echo/v4 v4.13.3
)

require (
	github.com/labstack/gommon v0.4.2 // indirect
	github.com/mattn/go-colorable v0.1.13 // indirect
	github.com/mattn/go-isatty v0.0.20 // indirect
	github.com/valyala/bytebufferpool v1.0.0 // indirect
	github.com/valyala/fasttemplate v1.2.2 // indirect
	golang.org/x/crypto v0.31.0 // indirect
	golang.org/x/net v0.33.0 // indirect
	golang.org/x/sys v0.28.0 // indirect
	golang.org/x/text v0.21.0 // indirect
	golang.org/x/time v0.8.0 // indirect
	gopkg.in/yaml.v3 v3.0.1 // indirect
)

replace (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go => ../..
	github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/echo => ../../adapter/echo
)
