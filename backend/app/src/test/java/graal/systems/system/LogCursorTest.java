// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogCursorTest {

    private static final Instant T = Instant.parse("2026-10-19T10:00:00.500Z");

    private static LogEntry line(String source, Instant at) {
        return LogLines.entry(at, source, "m", "info");
    }

    @Test
    @DisplayName("without a cursor: everything is new, read from the start of the run")
    void start() {
        LogCursor cursor = LogCursor.parse(null);
        assertThat(cursor.since("driver")).isNull();
        assertThat(cursor.accepts("driver", T, 0)).isTrue();
    }

    @Test
    @DisplayName("two lines with the same timestamp: the second one is no longer lost")
    void sameInstantIsNotLost() {
        LogCursor next = LogCursor.parse(LogCursor.start().advance(List.of(line("driver", T))).encode());
        assertThat(next.accepts("driver", T, 0)).as("already delivered").isFalse();
        assertThat(next.accepts("driver", T, 1)).as("same timestamp, next rank").isTrue();
        assertThat(next.accepts("driver", T.plusNanos(1), 0)).isTrue();
        assertThat(next.since("driver")).as("Kubernetes sinceTime: to the second").isEqualTo(Instant.parse("2026-10-19T10:00:00Z"));
    }

    @Test
    @DisplayName("the sources each advance on their own side: a lagging pod loses nothing")
    void sourcesAreIndependent() {
        LogCursor next = LogCursor.parse(LogCursor.start()
                .advance(List.of(line("driver", T.plusSeconds(60)), line("worker-0", T))).encode());
        assertThat(next.accepts("worker-0", T.plusSeconds(1), 0)).as("earlier than the driver, but new for this pod").isTrue();
        assertThat(next.accepts("driver", T.plusSeconds(1), 0)).isFalse();
        assertThat(next.accepts("new", T, 0)).as("unknown source: from the start").isTrue();
    }

    @Test
    @DisplayName("the rank accumulates over several reads at an equal timestamp")
    void rankAccumulates() {
        LogCursor once = LogCursor.start().advance(List.of(line("driver", T), line("driver", T)));
        LogCursor twice = LogCursor.parse(once.encode()).advance(List.of(line("driver", T)));
        assertThat(twice.accepts("driver", T, 2)).isFalse();
        assertThat(twice.accepts("driver", T, 3)).isTrue();
    }

    @Test
    @DisplayName("old cursor (Base64 of an ISO date): still read, strictly after")
    void legacy() {
        String raw = Base64.getEncoder().encodeToString("2026-10-19T10:00:00.5Z".getBytes(StandardCharsets.UTF_8));
        LogCursor legacy = LogCursor.parse(raw);
        assertThat(legacy.accepts("driver", T, 0)).isFalse();
        assertThat(legacy.accepts("driver", T.plusMillis(1), 0)).isTrue();
        LogCursor next = LogCursor.parse(legacy.advance(List.of(line("driver", T.plusSeconds(1)))).encode());
        assertThat(next.accepts("worker-0", T, 0)).as("silent source: inclusive resume, without loss").isTrue();
    }

    @Test
    @DisplayName("too many sources: fallback to the oldest position, duplicates possible, no loss")
    void tooManySources() {
        List<LogEntry> lines = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            lines.add(line("executor-with-a-long-name-" + i, T.plusSeconds(i)));
        }
        String encoded = LogCursor.start().advance(lines).encode();
        assertThat(encoded.length()).isLessThanOrEqualTo(LogCursor.MAX_ENCODED);
        LogCursor folded = LogCursor.parse(encoded);
        assertThat(folded.accepts("executor-with-a-long-name-199", T, 0)).isTrue();
        assertThat(folded.accepts("executor-with-a-long-name-0", T.minusSeconds(1), 0)).isFalse();
    }

    @Test
    @DisplayName("unreadable cursor: caller error")
    void invalid() {
        assertThatThrownBy(() -> LogCursor.parse("v2.@@@")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LogCursor.parse("not-a-date")).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("guessed level: error, warn, info")
    void levels() {
        assertThat(LogLines.level("26/10/19 10:00:00 ERROR SparkContext: boom")).isEqualTo("error");
        assertThat(LogLines.level("Traceback (most recent call last):")).isEqualTo("error");
        assertThat(LogLines.level("WARNING:root:disk almost full")).isEqualTo("warn");
        assertThat(LogLines.level("0 errors, finished")).isEqualTo("info");
        assertThat(LogLines.timestamp("2026-10-19T10:00:00.123456789Z bonjour")).isEqualTo(Instant.parse("2026-10-19T10:00:00.123456789Z"));
        assertThat(LogLines.timestamp("bonjour")).isNull();
    }
}
