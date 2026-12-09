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
 * Le statut d'un run encore {@code unknown} lu sur son Job Kubernetes ({@code JobManager#fixMissingStatus}, lecture
 * seule) : suivi des runs actif, un Job fini n'est pas rendu {@code complete}/{@code failed} avant l'événement de fin
 * qui porte les résultats (2026-11-26). Suivi coupé, le sondage est la seule source : rendu tel quel.
 */
class RemoteRunStatusTest {

    @ParameterizedTest(name = "Job {0}, suivi {1} → {2}")
    @CsvSource({"complete,true,running", "failed,true,running", "running,true,running", "unknown,true,unknown",
            "complete,false,complete", "failed,false,failed", "running,false,running"})
    @DisplayName("un statut terminal du Job n'est pas rendu tant que le suivi des runs écrira la fin, avec ses résultats")
    void remoteStatus(String remote, boolean watcher, String expected) {
        assertThat(JobManager.remoteStatus(remote, watcher)).isEqualTo(expected);
    }
}
