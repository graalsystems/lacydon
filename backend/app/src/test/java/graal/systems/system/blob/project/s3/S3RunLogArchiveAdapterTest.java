// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob.project.s3;

import graal.systems.system.LogEntry;
import graal.systems.system.LogLines;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class S3RunLogArchiveAdapterTest {

    @Test
    @DisplayName("NDJSON gzip : aller-retour fidèle (horodatage à la nanoseconde, source, niveau, ANSI, guillemets)")
    void roundTrip() {
        List<LogEntry> entries = List.of(
                LogLines.entry(Instant.parse("2026-10-19T10:00:00.123456789Z"), "driver", "\u001b[31mrouge\u001b[0m \"cité\"", "error"),
                LogLines.entry(Instant.parse("2026-10-19T10:00:01Z"), "worker-0/init", "ligne\tavec tabulation", "info"));

        List<LogEntry> back = S3RunLogArchiveAdapter.decode(S3RunLogArchiveAdapter.encode(entries));

        assertThat(back).usingRecursiveComparison().isEqualTo(entries);
    }

    @Test
    @DisplayName("rangée sous le projet, par run")
    void key() {
        assertThat(S3RunLogArchiveAdapter.key("prj", "run")).isEqualTo("prj/runs/run/logs.ndjson.gz");
    }
}
