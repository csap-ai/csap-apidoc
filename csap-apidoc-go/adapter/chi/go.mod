module github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/chi

go 1.22

require (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go v1.6.0
	github.com/go-chi/chi/v5 v5.2.5
)

require gopkg.in/yaml.v3 v3.0.1 // indirect

// 仓库内开发用;发布时本模块与根模块打同一个版本号的 tag,replace 对使用方不生效。
replace github.com/csap-ai/csap-apidoc/csap-apidoc-go => ../..
