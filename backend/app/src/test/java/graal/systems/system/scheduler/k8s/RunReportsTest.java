package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Lot L4: the GRAAL_RUN_REPORT log line. */
class RunReportsTest {

    @Test
    @DisplayName("the LAST marked line wins, even behind a timestamp")
    void lastMarkedLineWins() {
        String log = "run\n2026-10-21T10:00:00Z GRAAL_RUN_REPORT {\"steps\":[]}\nlater\nGRAAL_RUN_REPORT {\"steps\":[{\"id\":\"a\"}]}\nExit with status 0\n";

        assertThat(RunReports.parse(log)).hasValueSatisfying(m -> assertThat(m).containsKey("steps")
                .extracting(x -> ((java.util.List<?>) x.get("steps")).size()).isEqualTo(1));
    }

    @Test
    @DisplayName("absent, not an object, invalid JSON or too big: nothing")
    void rejected() {
        assertThat(RunReports.parse(null)).isEmpty();
        assertThat(RunReports.parse("rien")).isEmpty();
        assertThat(RunReports.parse("GRAAL_RUN_REPORT [1]")).isEmpty();
        assertThat(RunReports.parse("GRAAL_RUN_REPORT {not")).isEmpty();
        assertThat(RunReports.parse("GRAAL_RUN_REPORT {\"x\":\"" + "a".repeat(RunReports.MAX_BYTES) + "\"}")).isEmpty();
    }

    @Test
    @DisplayName("strip: the big line does not eat up the cap of the kept log")
    void stripRemovesTheMarkedLine() {
        assertThat(RunReports.strip("a\nGRAAL_RUN_REPORT {\"x\":1}\nb")).isEqualTo("a\nb");
        assertThat(RunReports.strip("a\nb")).isEqualTo("a\nb");
        assertThat(RunReports.strip(null)).isNull();
    }
}
