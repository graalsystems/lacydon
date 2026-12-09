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

class RunEventFailureReasonsTest {

    @Test
    @DisplayName("un Job arrêté par sa podFailurePolicy (graal-sas, code 2 ou 3) fait échouer le run")
    void podFailurePolicyIsAFailure() {
        // Raison relevée sur dev le 2026-10-19 : « PodFailurePolicy … exit code 2 matching FailJob rule at index 0 »
        assertThat(RunEventWatcher.isJobFailure("PodFailurePolicy")).isTrue();
    }

    @Test
    @DisplayName("les raisons d'échec déjà connues le restent, la réussite et la création n'en sont pas")
    void knownReasons() {
        assertThat(RunEventWatcher.isJobFailure("Failed")).isTrue();
        assertThat(RunEventWatcher.isJobFailure("BackoffLimitExceeded")).isTrue();
        assertThat(RunEventWatcher.isJobFailure("DeadlineExceeded")).isTrue();
        assertThat(RunEventWatcher.isJobFailure("Completed")).isFalse();
        assertThat(RunEventWatcher.isJobFailure("SuccessfulCreate")).isFalse();
        assertThat(RunEventWatcher.isJobFailure(null)).isFalse();
    }
}
