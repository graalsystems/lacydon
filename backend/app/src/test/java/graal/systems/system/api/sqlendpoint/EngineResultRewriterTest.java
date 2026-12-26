package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.sym.ByteQuadsCanonicalizer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What is held of a page while it passes, and how a page that cannot go on ends (ADR 0139). */
class EngineResultRewriterTest {

    private static final int CHUNK = 8_192;
    private static final String QUERY = "20261225_183825_00009_jej7v";
    private static final JsonMapper STRICT = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private static final String ROWS = "[[1,\"a\\\"]}\"],[2,null],[3,{\"x\":[1,[2,\"\u00e9\"]]}]]";
    /** In the order of the engine, with a field this endpoint does not pass on. */
    private static final String BEFORE_THE_ERROR = "{\"id\":\"" + QUERY + "\",\"infoUri\":\"http://engine:8080/ui/query.html?" + QUERY
            + "\",\"partialCancelUri\":\"https://engine:8443/v1/statement/executing/partialCancel/" + QUERY + "/1/y1bb/1\","
            + "\"nextUri\":\"https://engine:8443/v1/statement/executing/" + QUERY + "/y1bb/2\",\"columns\":[{\"name\":\"n\",\"type\":"
            + "\"integer\",\"typeSignature\":{\"rawType\":\"integer\",\"arguments\":[]}},{\"name\":\"s\",\"type\":\"varchar\"}],\"data\":"
            + ROWS + ",\"stats\":{\"state\":\"RUNNING\",\"queued\":false,\"nodes\":3},\"other\":{\"a\":[1,{\"b\":2}]},";
    private static final String AFTER_IT = "\"warnings\":[{\"message\":\"w\"},{\"message\":\"w2\"}],\"updateType\":\"x\",\"updateCount\":3}";
    private static final String ERROR = "\"error\":{\"message\":\"no such column\",\"errorCode\":7,\"errorName\":\"COLUMN_NOT_FOUND\","
            + "\"errorType\":\"USER_ERROR\"},";

    private final EngineResultRewriter page = new EngineResultRewriter("https://sql.example.org");
    private final ByteArrayOutputStream client = new ByteArrayOutputStream();
    private int fed;

    /** As the engine sends it: a chunk at a time. */
    private void feed(byte[] bytes, int chunk) {
        for (int at = 0; at < bytes.length; at += chunk) {
            byte[] some = Arrays.copyOfRange(bytes, at, Math.min(bytes.length, at + chunk));
            this.fed += some.length;
            this.client.writeBytes(this.page.feed(some));
        }
    }

    private String through(String json) {
        feed(json.getBytes(StandardCharsets.UTF_8), CHUNK);
        this.client.writeBytes(this.page.finish());
        return this.client.toString(StandardCharsets.UTF_8);
    }

    private JsonNode stopped() {
        this.client.writeBytes(this.page.stop(QUERY, "REMOTE_HOST_GONE", "gone"));
        return STRICT.readTree(this.client.toByteArray());
    }

    private static String data(String row) {
        return "{\"id\":\"q\",\"data\":[[1,\"first\"],[" + row + "]],\"stats\":{\"state\":\"FINISHED\"}}";
    }

    @Test
    @DisplayName("a value longer than the limit stops the page while it is read, not once it is held whole")
    void valueTooLarge() {
        assertThatThrownBy(() -> through(data("2,\"" + "a".repeat(20_000_000) + "\""))).isInstanceOf(EngineResultRewriter.TooLarge.class)
                .hasMessageContaining("a row, or a message, of more than 2 MB");
        assertThat(this.fed).isLessThan(2 * EngineResultRewriter.MAX_ROW);
        assertThat(stopped().path("data").toString()).isEqualTo("[[1,\"first\"]]");
    }

    @Test
    @DisplayName("so does a row of many values, each of them short enough")
    void rowTooLarge() {
        String value = "\"" + "a".repeat(EngineResultRewriter.MAX_ROW / 10) + "\"";
        assertThatThrownBy(() -> through(data("2," + String.join(",", java.util.Collections.nCopies(100, value)))))
                .isInstanceOf(EngineResultRewriter.TooLarge.class);
        assertThat(this.fed).isLessThan(2 * EngineResultRewriter.MAX_ROW);
        assertThat(stopped().path("data").toString()).isEqualTo("[[1,\"first\"]]");
    }

    @Test
    @DisplayName("a row almost as long as the limit passes unchanged, and so do many of them")
    void longEnough() {
        String value = "b".repeat(EngineResultRewriter.MAX_ROW - 100);
        String json = "{\"id\":\"q\",\"data\":[[\"" + String.join("\"],[\"", value, value, value) + "\"]]}";
        assertThat(through(json)).isEqualTo(json);
    }

    @Test
    @DisplayName("the key of a map is a value like another: as long as one, and not kept once the page has passed")
    void mapKeys() {
        StringBuilder rows = new StringBuilder();
        for (int row = 0; row < 25; row++) {
            StringBuilder map = new StringBuilder();
            for (int key = 0; key < 20; key++) {
                map.append(key == 0 ? "" : ",").append('"').append(row).append('_').append(key).append("k".repeat(60_000)).append("\":1");
            }
            rows.append(row == 0 ? "" : ",").append("[{").append(map).append("}]");
        }
        String json = "{\"id\":\"q\",\"data\":[" + rows + "]}";
        assertThat(through(json)).isEqualTo(json);
        var names = (ByteQuadsCanonicalizer) ReflectionTestUtils.getField(
                ReflectionTestUtils.getField(EngineResultRewriter.class, "FACTORY"), "_byteSymbolCanonicalizer");
        assertThat(names.size()).isZero();
    }

    @Test
    @DisplayName("a value nested deeper than the limit stops the page, and the answer says so")
    void nestedTooDeep() {
        String deep = "[".repeat(EngineResultRewriter.MAX_DEPTH - 3) + "]".repeat(EngineResultRewriter.MAX_DEPTH - 3);
        String json = data("2," + deep);
        assertThat(new EngineResultRewriterTest().through(json)).contains(deep);
        assertThatThrownBy(() -> through(data("2,[" + deep + "]"))).isInstanceOf(EngineResultRewriter.TooLarge.class)
                .hasMessageContaining("nested more than 500 deep");
        assertThat(stopped().path("data").toString()).isEqualTo("[[1,\"first\"]]");
    }

    @Test
    @DisplayName("a whole page keeps its rows, and names the next page last: with nothing after it to go wrong")
    void nextPageLast() {
        String passed = through(BEFORE_THE_ERROR + AFTER_IT);
        assertThat(passed).endsWith(",\"nextUri\":\"https://sql.example.org/v1/statement/executing/" + QUERY + "/y1bb/2\"}")
                .doesNotContain("engine:").doesNotContain("other");
        assertThat(STRICT.readTree(passed).path("data")).isEqualTo(STRICT.readTree(ROWS));
        assertThat(this.page.nextPath()).endsWith("/y1bb/2");
        assertThat(this.page.stop(QUERY, "REMOTE_HOST_GONE", "gone")).isEmpty();
        assertThat(this.page.nextPath()).endsWith("/y1bb/2");
        assertThat(this.page.stopped()).isFalse();
    }

    @ParameterizedTest(name = "in chunks of {0} bytes")
    @ValueSource(ints = {1, 7, 100_000})
    @DisplayName("a page interrupted at any byte ends as a page: its whole rows, no next page, and one error")
    void interruptedAnywhere(int chunk) {
        JsonNode rows = STRICT.readTree(ROWS);
        for (String json : new String[]{BEFORE_THE_ERROR + AFTER_IT, BEFORE_THE_ERROR + ERROR + AFTER_IT}) {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            int told = json.contains(ERROR) ? (json.substring(0, json.indexOf(ERROR)) + ERROR).getBytes(StandardCharsets.UTF_8).length - 1
                    : Integer.MAX_VALUE;
            int kept = 0;
            for (int length = 0; length < bytes.length; length++) {
                EngineResultRewriterTest test = new EngineResultRewriterTest();
                test.feed(Arrays.copyOf(bytes, length), chunk);
                JsonNode page = test.stopped();
                assertThat(page.path("error").path("errorName").asString()).isEqualTo(test.page.errorName())
                        .isEqualTo(length < told ? "REMOTE_HOST_GONE" : "COLUMN_NOT_FOUND");
                assertThat(page.path("id").asString()).isEqualTo(QUERY);
                assertThat(page.path("stats").path("nodes").asInt(-1)).isZero();
                assertThat(page.path("warnings").isArray()).isTrue();
                assertThat(page.has("nextUri")).isFalse();
                assertThat(test.page.nextPath()).isNull();
                assertThat(test.page.stopped()).isTrue();
                assertThat(page.path("data").size()).isGreaterThanOrEqualTo(kept);
                kept = page.path("data").size();
                for (int row = 0; row < kept; row++) {
                    assertThat(page.path("data").get(row)).isEqualTo(rows.get(row));
                }
            }
            assertThat(kept).isEqualTo(rows.size());
        }
    }

    @Test
    @DisplayName("an error that repeats a value in each of its causes is not held whole, and is told in one sentence")
    void longError() {
        String said = "Cannot cast '" + "c ".repeat(500_000) + "' to INT";
        StringBuilder causes = new StringBuilder("null");
        for (int i = 0; i < 20; i++) {
            causes = new StringBuilder("{\"type\":\"x\",\"message\":\"" + said + "\",\"cause\":" + causes + ",\"stack\":[\"at a.b(C.java:1)\"]}");
        }
        String json = "{\"id\":\"q\",\"stats\":{\"state\":\"FAILED\"},\"error\":{\"message\":\"" + said + "\",\"errorCode\":7,"
                + "\"errorName\":\"INVALID_CAST_ARGUMENT\",\"errorType\":\"USER_ERROR\",\"failureInfo\":" + causes + "}}";
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        this.page.feed(Arrays.copyOf(bytes, bytes.length - 2));
        var held = (ByteArrayOutputStream) ReflectionTestUtils.getField(this.page, "captured");
        assertThat(held.size()).isLessThan(30 * EngineResultRewriter.MAX_WORDS);

        JsonNode error = STRICT.readTree(new EngineResultRewriterTest().through(json)).path("error");
        assertThat(error.path("message").asString()).startsWith("Cannot cast 'c c ").hasSizeLessThan(2 * TrinoMessages.MAX_SAID);
        assertThat(error.path("errorName").asString()).isEqualTo("INVALID_CAST_ARGUMENT");
        assertThat(error.toString()).doesNotContain("C.java").hasSizeLessThan(6 * TrinoMessages.MAX_SAID);
    }
}
