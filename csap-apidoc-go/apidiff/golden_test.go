package apidiff

import (
	"bytes"
	"encoding/json"
	"flag"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
	"time"
)

// 黄金用例:团队版(csap-apidoc-team,Java)移植了本包的对比规则,两边必须给出完全相同的结论。
// 本测试生成 testdata/golden/,Java 测试(ApiDiffGoldenTest)读同一批文件。
// 改了规则后运行:go test ./apidiff -run Golden -update
var update = flag.Bool("update", false, "重新生成 testdata/golden")

const goldenDir = "testdata/golden"

type goldenCase struct {
	// Old / New 是 /csap/apidoc 的返回(或快照);OldFile / NewFile 引用 testdata 下的完整文档
	Old      any      `json:"old,omitempty"`
	New      any      `json:"new,omitempty"`
	OldFile  string   `json:"oldFile,omitempty"`
	NewFile  string   `json:"newFile,omitempty"`
	Ignore   string   `json:"ignore,omitempty"`
	Expected []Change `json:"expected"`
}

func readObj(t *testing.T, file string) obj {
	t.Helper()
	b, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	var root obj
	if err := json.Unmarshal(b, &root); err != nil {
		t.Fatal(err)
	}
	return root
}

func clone(v obj) obj {
	b, _ := json.Marshal(v)
	var out obj
	_ = json.Unmarshal(b, &out)
	return out
}

// onlyTarget 把完整文档裁成只含目标接口,避免用例文件过大。
func onlyTarget(t *testing.T, file string) (obj, string) {
	t.Helper()
	root := readObj(t, file)
	data := root["data"].(obj)
	target := firstMethod(t, data)
	for _, c := range data["apiList"].([]any) {
		for _, m := range c.(obj)["methodList"].([]any) {
			if m.(obj)["key"] == target["key"] {
				ctl := clone(c.(obj))
				ctl["methodList"] = []any{m}
				return obj{"data": obj{"apiList": []any{ctl}}}, target["key"].(string)
			}
		}
	}
	t.Fatal("找不到目标接口")
	return nil, ""
}

func first(v any) obj { return v.([]any)[0].(obj) }

func appendParam(model obj, p obj) { model["parameters"] = append(anySlice(model["parameters"]), p) }

func dropFirstParam(models any) {
	for _, md := range models.([]any) {
		if ps := anySlice(md.(obj)["parameters"]); len(ps) > 0 {
			md.(obj)["parameters"] = ps[1:]
			return
		}
	}
}

func goldenCases(t *testing.T) map[string]goldenCase {
	t.Helper()
	cases := map[string]goldenCase{}
	for lang, file := range fixtures {
		base, _ := onlyTarget(t, file)
		// mut 在目标接口上做改动;pre 同时作用于新旧两份
		add := func(name string, pre, mut func(m, ctl obj)) {
			o, n := clone(base), clone(base)
			apply := func(root obj, f func(m, ctl obj)) {
				if f != nil {
					ctl := first(root["data"].(obj)["apiList"])
					f(first(ctl["methodList"]), ctl)
				}
			}
			apply(o, pre)
			apply(n, pre)
			apply(n, mut)
			cases[lang+"-"+name] = goldenCase{Old: o, New: n}
		}
		mut := func(name string, f func(m, ctl obj)) { add(name, nil, f) }

		mut("unchanged", nil)
		mut("endpoint-removed", func(_, ctl obj) { ctl["methodList"] = []any{} })
		mut("endpoint-hidden", func(m, _ obj) { m["hidden"] = true })
		mut("controller-hidden", func(_, ctl obj) { ctl["hidden"] = true })
		mut("hidden-method-list", func(m, ctl obj) { ctl["hiddenMethod"] = []any{m["name"]} })
		mut("response-field-removed", func(m, _ obj) { dropFirstParam(m["response"]) })
		mut("request-field-removed", func(m, _ obj) { dropFirstParam(m["request"]) })
		mut("request-required-added", func(m, _ obj) { params(m["request"])[0]["required"] = true })
		add("request-required-relaxed",
			func(m, _ obj) { params(m["request"])[0]["required"] = true },
			func(m, _ obj) { params(m["request"])[0]["required"] = false })
		add("response-required-relaxed",
			func(m, _ obj) { params(m["response"])[0]["required"] = true },
			func(m, _ obj) { params(m["response"])[0]["required"] = false })
		mut("type-changed", func(m, _ obj) { params(m["response"])[0]["dataType"] = "SomethingElse" })
		add("model-type-changed",
			func(m, _ obj) { params(m["response"])[0]["modelType"] = "OBJECT" },
			func(m, _ obj) { params(m["response"])[0]["modelType"] = "ARRAY" })
		add("field-paramtype-changed",
			func(m, _ obj) { params(m["request"])[0]["paramType"] = "BODY" },
			func(m, _ obj) { params(m["request"])[0]["paramType"] = "PATH" })
		add("endpoint-paramtype-changed",
			func(m, _ obj) { m["paramType"] = "BODY" },
			func(m, _ obj) { m["paramType"] = "DEFAULT" })
		mut("request-required-field-new", func(m, _ obj) {
			appendParam(first(m["request"]), obj{"name": "brandNew", "dataType": "String", "required": true})
		})
		mut("request-optional-field-new", func(m, _ obj) {
			appendParam(first(m["request"]), obj{"name": "brandNew", "dataType": "String"})
		})
		mut("response-field-new", func(m, _ obj) {
			appendParam(first(m["response"]), obj{"name": "brandNew", "dataType": "String"})
		})
		nested := func(leaves ...obj) func(m, ctl obj) {
			return func(m, _ obj) {
				ps := make([]any, len(leaves))
				for i, l := range leaves {
					ps[i] = l
				}
				appendParam(first(m["response"]), obj{"name": "wrap", "dataType": "Object",
					"parameters": []any{obj{"name": "direct", "dataType": "String"}},
					"children":   obj{"parameters": ps}})
			}
		}
		oldLeaf := nested(obj{"name": "a", "dataType": "String", "children": obj{"parameters": []any{obj{"name": "deep", "dataType": "int"}}}},
			obj{"name": "b", "dataType": "int"}, obj{"name": "secret", "dataType": "String", "hidden": true})
		add("nested-fields", nil, nil)
		cases[lang+"-nested-fields"] = func() goldenCase {
			o, n := clone(base), clone(base)
			oldLeaf(first(first(o["data"].(obj)["apiList"])["methodList"]), nil)
			nested(obj{"name": "a", "dataType": "String"}, obj{"name": "b", "dataType": "long"})(first(first(n["data"].(obj)["apiList"])["methodList"]), nil)
			return goldenCase{Old: o, New: n}
		}()
		mut("path-changed", func(m, _ obj) { m["paths"] = []any{"/moved/", "//twice//"} })
		mut("method-removed", func(m, _ obj) { m["methods"] = []any{"trace"} })
		mut("method-added", func(m, _ obj) { m["methods"] = append(anySlice(m["methods"]), "TRACE") })
		mut("renamed", func(m, _ obj) { m["key"] = "renamed.Key" })
		mut("replaced", func(m, _ obj) { m["key"] = "renamed.Key"; m["paths"] = []any{"/elsewhere"} })
		mut("deprecated", func(m, _ obj) { m["status"] = "DEPRECATED" })
		mut("description-changed", func(m, _ obj) {
			m["description"] = "新的说明 😀"
			params(m["response"])[0]["description"] = "字段的新说明"
		})
		mut("header-required-added", func(m, _ obj) {
			m["methodHeaders"] = append(anySlice(m["methodHeaders"]), obj{"key": "X-Tenant", "required": true},
				obj{"key": "X-Trace"}, obj{"key": "X-Hidden", "hidden": true, "required": true})
		})
		add("header-changes",
			func(m, _ obj) {
				m["methodHeaders"] = []any{obj{"key": "X-A"}, obj{"key": "X-B", "required": true}, obj{"key": "X-C"}}
			},
			func(m, _ obj) {
				m["methodHeaders"] = []any{obj{"key": "X-A", "required": true}, obj{"key": "X-B"}}
			})
		mut("validate-tightened", func(m, _ obj) {
			params(m["request"])[0]["validate"] = []any{obj{"type": "NotEmpty", "code": "1", "level": 1}}
		})
		add("validate-relaxed",
			func(m, _ obj) {
				params(m["request"])[0]["validate"] = []any{obj{"type": "Size", "pattern": "1,5", "code": "2", "level": 2}, obj{"type": "NotNull"}}
			},
			func(m, _ obj) { params(m["request"])[0]["validate"] = []any{obj{"type": "NotNull"}} })
		add("length-decreased",
			func(m, _ obj) { params(m["request"])[0]["length"] = 64 },
			func(m, _ obj) { params(m["request"])[0]["length"] = 32 })
		mut("duplicate-ids", func(m, ctl obj) {
			dup := clone(m)
			dup["paths"] = []any{"/dup"}
			ctl["methodList"] = []any{m, dup}
		})
		mut("no-key", func(m, _ obj) { delete(m, "key") })

		ig := cases[lang+"-response-field-removed"]
		ig.Ignore = "# 注释\n*  field.removed  *   # 行尾注释\n"
		cases[lang+"-ignored-field"] = ig
		cases[lang+"-ignored-endpoint"] = goldenCase{Old: cases[lang+"-endpoint-removed"].Old, New: cases[lang+"-endpoint-removed"].New,
			Ignore: "a*z*z endpoint.removed\n*.*  endpoint.*\n"}
		cases[lang+"-ignore-miss"] = goldenCase{Old: cases[lang+"-endpoint-removed"].Old, New: cases[lang+"-endpoint-removed"].New,
			Ignore: "nothing.matches\n* field.removed\n"}
	}

	enumDoc := func(docEnums []any, enumList obj) obj {
		return obj{"data": obj{"apiList": []any{}, "docEnumList": docEnums, "enumList": enumList}}
	}
	e := func(name string, codes ...string) obj {
		var list []any
		for _, c := range codes {
			list = append(list, obj{"code": c})
		}
		return obj{"name": name, "enumList": list}
	}
	cases["enums"] = goldenCase{
		Old: enumDoc([]any{e("Status", "A", "B"), e("Gone", "X"), e("Empty")}, obj{
			"Color": []any{obj{"code": "R"}, obj{"name": "G"}, obj{"value": 3}, obj{"value": 1000000}, obj{"value": 0.5},
				obj{"value": 1e-7}, obj{"value": 100000}, obj{"value": true}, obj{"code": "", "name": "N"}, obj{"code": nil}, obj{"other": "x"}},
			"NoKeys": []any{obj{"other": "x"}},
		}),
		New: enumDoc([]any{e("Status", "B", "C"), e("Fresh", "Y"), obj{"value": "ByValue", "enumList": []any{obj{"name": "n1"}}}}, obj{
			"Color": []any{obj{"code": "R"}},
		}),
	}
	cases["cross-language"] = goldenCase{OldFile: "java-example.json", NewFile: "go-example.json"}
	cases["cross-language-reverse"] = goldenCase{OldFile: "go-example.json", NewFile: "java-example.json"}
	return cases
}

func goldenDoc(t *testing.T, inline any, file string) *Doc {
	t.Helper()
	var b []byte
	var err error
	if file != "" {
		b, err = os.ReadFile(filepath.Join("testdata", file))
	} else {
		b, err = json.Marshal(inline)
	}
	if err != nil {
		t.Fatal(err)
	}
	d, err := Parse(b, "golden")
	if err != nil {
		t.Fatal(err)
	}
	return d
}

func goldenFiles(t *testing.T) map[string][]byte {
	t.Helper()
	files := map[string][]byte{}
	encode := func(v any) []byte {
		var b bytes.Buffer
		enc := json.NewEncoder(&b)
		enc.SetEscapeHTML(false)
		if err := enc.Encode(v); err != nil {
			t.Fatal(err)
		}
		return b.Bytes()
	}
	for name, c := range goldenCases(t) {
		o, n := goldenDoc(t, c.Old, c.OldFile), goldenDoc(t, c.New, c.NewFile)
		rules, err := ParseIgnore(strings.NewReader(c.Ignore))
		if err != nil {
			t.Fatal(err)
		}
		c.Expected = NewReport(o, n, rules).Changes
		if c.Expected == nil {
			c.Expected = []Change{}
		}
		files[name+".json"] = encode(c)
	}
	// 快照格式:两边抽出的精简文档也必须一致
	for lang, file := range fixtures {
		d := goldenDoc(t, nil, filepath.Base(file))
		d.Source = ""
		b, err := d.Snapshot(time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC))
		if err != nil {
			t.Fatal(err)
		}
		files["snapshot-"+lang+".snapshot"] = b
	}
	return files
}

func TestGolden(t *testing.T) {
	files := goldenFiles(t)
	if *update {
		if err := os.RemoveAll(goldenDir); err != nil {
			t.Fatal(err)
		}
		if err := os.MkdirAll(goldenDir, 0o755); err != nil {
			t.Fatal(err)
		}
		for name, b := range files {
			if err := os.WriteFile(filepath.Join(goldenDir, name), b, 0o644); err != nil {
				t.Fatal(err)
			}
		}
		return
	}
	entries, err := os.ReadDir(goldenDir)
	if err != nil {
		t.Fatal(err)
	}
	var have []string
	for _, e := range entries {
		have = append(have, e.Name())
	}
	var want []string
	for name := range files {
		want = append(want, name)
	}
	sort.Strings(have)
	sort.Strings(want)
	if strings.Join(have, "\n") != strings.Join(want, "\n") {
		t.Fatalf("黄金用例文件不一致,运行 go test ./apidiff -run Golden -update\n现有: %v\n应有: %v", have, want)
	}
	for name, b := range files {
		old, err := os.ReadFile(filepath.Join(goldenDir, name))
		if err != nil {
			t.Fatal(err)
		}
		if !bytes.Equal(old, b) {
			t.Errorf("%s 过期,运行 go test ./apidiff -run Golden -update 后同步 Java 实现", name)
		}
	}
}
