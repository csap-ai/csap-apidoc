package apidoc

import (
	"slices"
	"testing"

	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/model"
	"github.com/csap-ai/csap-apidoc/csap-apidoc-go/strategy"
)

// 接口级(Operation.Hidden)和分组级(GroupInfo.Hidden)隐藏都只是不进文档,过滤掩码和校验项照常生成。
func TestHiddenKeepsFilterAndChecks(t *testing.T) {
	rule := strategy.MethodRules{
		Request: map[string]strategy.FieldRule{
			"request.name": {Required: model.Bool(true), Validate: []strategy.ValidateRule{{Type: "NotEmpty", Code: "1001"}}},
		},
		Response: map[string]strategy.FieldRule{"data.id": {Include: model.Bool(true)}},
	}
	type body struct {
		Name string `json:"name"`
	}
	d := New(Options{
		Strategies: []strategy.Strategy{strategy.NewMemory(strategy.Rules{"V.op": rule, "H.op": rule, "G.op": rule})},
		Wrapper:    &Wrapper{Type: apiResult{}},
	})
	d.Group(GroupInfo{Name: "G", Hidden: true})
	d.Register("POST", "/v", Op("V", "op").Body(body{}).Resp(team{}), "")
	d.Register("POST", "/h", Op("H", "op").Body(body{}).Resp(team{}).Hidden(), "")
	d.Register("POST", "/g", Op("G", "op").Body(body{}).Resp(team{}), "")
	snap := d.Snapshot()

	visible := snap.Endpoint("POST", "/v")
	want := render(t, visible.ResponseMask, apiResult{Code: "0", Data: team{ID: 1, Name: "a"}})
	for _, p := range []string{"/h", "/g"} {
		ep := snap.Endpoint("POST", p)
		if ep == nil || ep.ResponseMask == nil || !ep.Doc.Hidden {
			t.Fatalf("%s: endpoint %+v", p, ep)
		}
		if got := render(t, ep.ResponseMask, apiResult{Code: "0", Data: team{ID: 1, Name: "a"}}); got != want {
			t.Fatalf("%s: got %s want %s", p, got, want)
		}
		if len(ep.Checks) != 1 || len(ep.Checks) != len(visible.Checks) || !ep.Checks[0].Required || ep.Checks[0].Rules[0].Code != "1001" {
			t.Fatalf("%s: checks %+v", p, ep.Checks)
		}
	}

	if len(snap.Doc.ApiList) != 1 || snap.Doc.ApiList[0].Name != "V" {
		t.Fatalf("doc: %+v", snap.Doc.ApiList)
	}
	for _, g := range []string{"H", "G"} {
		if snap.Controller(g) != nil || snap.Method(g, g+".op") != nil || snap.FullMethod(g+".op") != nil {
			t.Fatalf("%s should not be listed", g)
		}
	}
	if keys := snap.RuleKeys(); !slices.Equal(keys, []string{"V.op"}) {
		t.Fatalf("rule keys: %v", keys)
	}
}
