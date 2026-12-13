module github.com/csap-ai/csap-apidoc/csap-apidoc-go/examples/chi-basic

go 1.22

require (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go v1.6.0
	github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/chi v1.6.0
	github.com/go-chi/chi/v5 v5.2.5
)

require gopkg.in/yaml.v3 v3.0.1 // indirect

replace (
	github.com/csap-ai/csap-apidoc/csap-apidoc-go => ../..
	github.com/csap-ai/csap-apidoc/csap-apidoc-go/adapter/chi => ../../adapter/chi
)
