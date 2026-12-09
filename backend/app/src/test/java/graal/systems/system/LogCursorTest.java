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
    @DisplayName("sans curseur : tout est nouveau, lecture depuis le début du run")
    void start() {
        LogCursor cursor = LogCursor.parse(null);
        assertThat(cursor.since("driver")).isNull();
        assertThat(cursor.accepts("driver", T, 0)).isTrue();
    }

    @Test
    @DisplayName("deux lignes de même horodatage : la seconde n'est plus perdue")
    void sameInstantIsNotLost() {
        LogCursor next = LogCursor.parse(LogCursor.start().advance(List.of(line("driver", T))).encode());
        assertThat(next.accepts("driver", T, 0)).as("déjà livrée").isFalse();
        assertThat(next.accepts("driver", T, 1)).as("même horodatage, rang suivant").isTrue();
        assertThat(next.accepts("driver", T.plusNanos(1), 0)).isTrue();
        assertThat(next.since("driver")).as("sinceTime de Kubernetes : à la seconde").isEqualTo(Instant.parse("2026-10-19T10:00:00Z"));
    }

    @Test
    @DisplayName("les sources avancent chacune de leur côté : un pod en retard ne perd rien")
    void sourcesAreIndependent() {
        LogCursor next = LogCursor.parse(LogCursor.start()
                .advance(List.of(line("driver", T.plusSeconds(60)), line("worker-0", T))).encode());
        assertThat(next.accepts("worker-0", T.plusSeconds(1), 0)).as("plus tôt que le driver, mais nouveau pour ce pod").isTrue();
        assertThat(next.accepts("driver", T.plusSeconds(1), 0)).isFalse();
        assertThat(next.accepts("nouveau", T, 0)).as("source inconnue : depuis le début").isTrue();
    }

    @Test
    @DisplayName("le rang s'accumule sur plusieurs lectures à horodatage égal")
    void rankAccumulates() {
        LogCursor once = LogCursor.start().advance(List.of(line("driver", T), line("driver", T)));
        LogCursor twice = LogCursor.parse(once.encode()).advance(List.of(line("driver", T)));
        assertThat(twice.accepts("driver", T, 2)).isFalse();
        assertThat(twice.accepts("driver", T, 3)).isTrue();
    }

    @Test
    @DisplayName("ancien curseur (Base64 d'une date ISO) : toujours lu, strictement après")
    void legacy() {
        String raw = Base64.getEncoder().encodeToString("2026-10-19T10:00:00.5Z".getBytes(StandardCharsets.UTF_8));
        LogCursor legacy = LogCursor.parse(raw);
        assertThat(legacy.accepts("driver", T, 0)).isFalse();
        assertThat(legacy.accepts("driver", T.plusMillis(1), 0)).isTrue();
        LogCursor next = LogCursor.parse(legacy.advance(List.of(line("driver", T.plusSeconds(1)))).encode());
        assertThat(next.accepts("worker-0", T, 0)).as("source muette : reprise inclusive, sans perte").isTrue();
    }

    @Test
    @DisplayName("trop de sources : repli sur la plus ancienne position, doublons possibles, aucune perte")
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
    @DisplayName("curseur illisible : erreur de l'appelant")
    void invalid() {
        assertThatThrownBy(() -> LogCursor.parse("v2.@@@")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LogCursor.parse("pas-une-date")).isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("niveau deviné : error, warn, info")
    void levels() {
        assertThat(LogLines.level("26/10/19 10:00:00 ERROR SparkContext: boom")).isEqualTo("error");
        assertThat(LogLines.level("Traceback (most recent call last):")).isEqualTo("error");
        assertThat(LogLines.level("WARNING:root:disque presque plein")).isEqualTo("warn");
        assertThat(LogLines.level("0 errors, terminé")).isEqualTo("info");
        assertThat(LogLines.timestamp("2026-10-19T10:00:00.123456789Z bonjour")).isEqualTo(Instant.parse("2026-10-19T10:00:00.123456789Z"));
        assertThat(LogLines.timestamp("bonjour")).isNull();
    }
}
