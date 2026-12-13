package ai.csap.apidoc.team.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import ai.csap.apidoc.team.common.Json;
import ai.csap.apidoc.team.release.ApiDiff;
import ai.csap.apidoc.team.release.ApiDoc;
import ai.csap.apidoc.team.release.IgnoreRules;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 与 Go {@code csap-apidoc-diff} 的结论一致性:黄金用例由 Go 测试生成
 * ({@code go test ./apidiff -run Golden -update}),这里要求 Java 给出完全相同的结果。
 */
class ApiDiffGoldenTest {

    private static final Path TESTDATA = Path.of("..", "..", "csap-apidoc-go", "apidiff", "testdata");
    private static final Path GOLDEN = TESTDATA.resolve("golden");

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiDoc doc(JsonNode c, String inline, String file) {
        return ApiDoc.parse(c.has(file) ? read(TESTDATA.resolve(c.get(file).asText())) : c.get(inline).toString());
    }

    @TestFactory
    Stream<DynamicTest> sameChangesAsGo() throws IOException {
        List<Path> files;
        try (var s = Files.list(GOLDEN)) {
            files = s.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
        assertTrue(files.size() > 50, "黄金用例缺失: " + GOLDEN.toAbsolutePath());
        return files.stream().map(p -> DynamicTest.dynamicTest(p.getFileName().toString(), () -> {
            JsonNode c = Json.MAPPER.readTree(read(p));
            ApiDoc oldDoc = doc(c, "old", "oldFile");
            ApiDoc newDoc = doc(c, "new", "newFile");
            String ignore = c.path("ignore").asText("");
            List<ApiDiff.Change> changes = IgnoreRules.apply(ApiDiff.diff(oldDoc, newDoc), IgnoreRules.parse(ignore));
            assertEquals(c.get("expected"), Json.MAPPER.readTree(Json.write(changes)));

            // 存库再读回来(快照格式),结论不变
            List<ApiDiff.Change> again = IgnoreRules.apply(
                    ApiDiff.diff(ApiDoc.parse(oldDoc.toSnapshot(1)), ApiDoc.parse(newDoc.toSnapshot(0))), IgnoreRules.parse(ignore));
            assertEquals(changes, again);
        }));
    }

    @Test
    void snapshotsMatchGo() throws IOException {
        for (String lang : new String[] {"java", "go"}) {
            ObjectNode expected = (ObjectNode) Json.MAPPER.readTree(read(GOLDEN.resolve("snapshot-" + lang + ".snapshot")));
            expected.remove("createdAt");
            ApiDoc d = ApiDoc.parse(read(TESTDATA.resolve(lang + "-example.json")));
            assertEquals(expected, Json.MAPPER.readTree(d.toSnapshot(0)), lang);
        }
    }

    @Test
    void contentHashIgnoresTitleAndVersion() {
        String doc = "{\"data\":{\"apiInfo\":{\"title\":\"a\",\"version\":\"%s\"},\"apiList\":[]}}";
        assertEquals(ApiDoc.parse(doc.formatted("1")).contentHash(), ApiDoc.parse(doc.formatted("2")).contentHash());
    }

    @Test
    void badInput() {
        assertThrows(IllegalArgumentException.class, () -> ApiDoc.parse("not json"));
        assertThrows(IllegalArgumentException.class, () -> ApiDoc.parse("{\"foo\":1}"));
        assertThrows(IllegalArgumentException.class, () -> ApiDoc.parse("{\"format\":\"other/9\"}"));
        assertThrows(IllegalArgumentException.class, () -> IgnoreRules.parse("a b c d"));
    }
}
