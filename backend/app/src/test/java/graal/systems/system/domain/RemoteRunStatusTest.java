package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The status of a still {@code unknown} run read from its Kubernetes Job ({@code JobManager#fixMissingStatus},
 * read only): run monitoring on, a finished Job is not returned {@code complete}/{@code failed} before the end
 * event that carries the results (2026-11-26). Monitoring off, polling is the only source: returned as is.
 */
class RemoteRunStatusTest {

    @ParameterizedTest(name = "Job {0}, tracking {1} → {2}")
    @CsvSource({"complete,true,running", "failed,true,running", "running,true,running", "unknown,true,unknown",
            "complete,false,complete", "failed,false,failed", "running,false,running"})
    @DisplayName("a terminal status of the Job is not returned while the run tracking is going to write the end, with its results")
    void remoteStatus(String remote, boolean watcher, String expected) {
        assertThat(JobManager.remoteStatus(remote, watcher)).isEqualTo(expected);
    }
}
