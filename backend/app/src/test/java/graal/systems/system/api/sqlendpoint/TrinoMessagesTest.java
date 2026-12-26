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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** What a sentence of the engine becomes before a person reads it (ADR 0139). */
class TrinoMessagesTest {

    @DisplayName("an address of the installation is hidden, wherever it is written")
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Failed to connect to 10.42.0.7:8443 now            | Failed to connect to [address] now
            see https://trino.example.org:8443/v1/info, please | see [address], please
            no host trino-1.data.svc.cluster.local:8080        | no host [address]
            no host TRINO.DATA.SVC                             | no host [address]
            read s3://bucket/a/b.parquet (broken)              | read [address] (broken)
            Failed to connect to 10.42.0.7.                    | Failed to connect to [address]
            Cannot reach 10.42.0.7:8080.                       | Cannot reach [address]
            Failed to connect to /10.42.0.7:8080               | Failed to connect to [address]
            host is [fd00:10:42::7]:8443                       | host is [address]
            host is fd00:10:42:0:0:0:0:7, sorry                | host is [address], sorry
            host is fe80::1%eth0                               | host is [address]
            cannot read from minio.storage:9000/lake           | cannot read from [address]
            cannot read from minio:9000                        | cannot read from [address]
            refused by proxy.internal:443                      | refused by [address]
            at 2026-12-25T10:30:45 or 12:30:45.123             | at 2026-12-25T10:30:45 or 12:30:45.123
            versions 1.2.3.4.5 and 483 of Type::name           | versions 1.2.3.4.5 and 483 of Type::name
            line 1:8: Column 'a.b' cannot be resolved          | line 1:8: Column 'a.b' cannot be resolved
            version 1.2.3 of 4.8                               | version 1.2.3 of 4.8
            """)
    void addresses(String said, String shown) {
        assertThat(TrinoMessages.withoutAddresses(said)).isEqualTo(shown);
    }

    @DisplayName("a quoted address is hidden, and so is one behind an equals sign")
    @ParameterizedTest
    @ValueSource(strings = {"host '10.0.0.7' refused", "host \"10.0.0.7\" refused", "host=10.0.0.7 refused", "(10.0.0.7)", "[10.0.0.7]",
            "host='fd00::7' refused", "host=fd00::7 refused", "(fd00::7)"})
    void quoted(String said) {
        assertThat(TrinoMessages.withoutAddresses(said)).contains("[address]").doesNotContain("10.0.0.7").doesNotContain("fd00");
    }

    @DisplayName("a million characters of the query repeated in an error cost nothing, whatever they are made of")
    @ParameterizedTest
    @ValueSource(strings = {"1.", "a.svc", "a", "://", ".", "1.1.1.1", "a ", "'", "-1.1.1.", ":", "a:",
            "a.a:", "[a:", "/::"})
    void longMessage(String piece) {
        String said = "Cannot cast '" + piece.repeat(1_000_000 / piece.length()) + "' to INT";
        String shown = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> TrinoMessages.withoutAddresses(said));
        assertThat(shown).startsWith("Cannot cast ").hasSizeLessThan(3 * TrinoMessages.MAX_SAID).endsWith("\u2026");
    }

    @DisplayName("a long message is cut between two words: half an address would not be recognized")
    @Test
    void cutBetweenWords() {
        String start = "a".repeat(TrinoMessages.MAX_SAID - 10) + " ";
        assertThat(TrinoMessages.withoutAddresses(start + "10.42.13.37 refused the connection")).isEqualTo(start.strip() + " \u2026");
        assertThat(TrinoMessages.withoutAddresses("b".repeat(5_000))).isEqualTo(" \u2026");
    }

    @DisplayName("a refused table, a missing one and a missing schema are one and the same error")
    @Test
    void refusedAndMissingAreOne() {
        ObjectNode refused = engineError(4, "PERMISSION_DENIED", "Access Denied: Cannot select from columns [a] in table t");
        ObjectNode table = engineError(46, "TABLE_NOT_FOUND", "line 1:15: Table 'iceberg.t.x' does not exist");
        ObjectNode schema = engineError(45, "SCHEMA_NOT_FOUND", "line 1:15: Schema 'x' does not exist");
        ObjectNode view = engineError(48, "INVALID_VIEW",
                "line 1:15: Failed analyzing stored view 'iceberg.t.v': Access Denied: Cannot select from columns [a] in table t");
        ObjectNode told = TrinoMessages.error(refused);
        assertThat(TrinoMessages.error(view)).isEqualTo(told);
        assertThat(TrinoMessages.error(table)).isEqualTo(told);
        assertThat(TrinoMessages.error(schema)).isEqualTo(told);
        assertThat(told.has("errorLocation")).isFalse();
        assertThat(told.path("errorCode").asInt(0)).isEqualTo(4);
        assertThat(told.toString()).doesNotContain("iceberg").doesNotContain("line 1");
    }

    private static ObjectNode engineError(int code, String name, String message) {
        ObjectNode engine = JsonMapper.builder().build().createObjectNode().put("errorCode", code).put("errorName", name)
                .put("errorType", "USER_ERROR").put("message", message);
        engine.putObject("errorLocation").put("lineNumber", 1).put("columnNumber", 15);
        return engine;
    }
}
