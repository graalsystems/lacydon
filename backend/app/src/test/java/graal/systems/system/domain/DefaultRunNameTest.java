package graal.systems.system.domain;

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

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A run's default name.
 *
 * <p>{@code s_system.run.name} and {@code s_system.workflow_run.name} are <strong>NOT NULL</strong>
 * in the database and <strong>optional in the contract</strong>. Without a name, the R2DBC driver threw
 * {@code IllegalArgumentException: Value for parameter name must not be null}, returned to the client as
 * <strong>500 {@code UNKNOWN}</strong> (measured on 2026-09-26, {@code POST /jobs/{id}/runs} without
 * {@code name}). A run name can be derived: we build it instead of refusing the call.</p>
 */
class DefaultRunNameTest {

    private static final Instant NOW = Instant.parse("2026-09-28T09:15:42.913Z");

    @Test
    @DisplayName("the job name, then the UTC instant to the second")
    void theJobNameThenTheInstant() {
        assertThat(JobManager.defaultRunName("job_conso_temp", NOW))
                .isEqualTo("job_conso_temp 2026-09-28 09:15:42 UTC");
    }

    @Test
    @DisplayName("sub-seconds are truncated, not rounded")
    void subSecondsAreTruncated() {
        assertThat(JobManager.defaultRunName("j", Instant.parse("2026-09-28T09:15:42.999Z")))
                .isEqualTo("j 2026-09-28 09:15:42 UTC");
    }

    @Test
    @DisplayName("a job without a name still yields a name: the column is NOT NULL")
    void anUnnamedJobStillYieldsAName() {
        for (String empty : new String[]{null, "", "   "}) {
            assertThat(JobManager.defaultRunName(empty, NOW)).isEqualTo("run 2026-09-28 09:15:42 UTC");
        }
    }

    @Test
    @DisplayName("the spaces around the job name do not leak into the run's name")
    void surroundingBlanksAreTrimmed() {
        assertThat(JobManager.defaultRunName("  job_conso_temp\t", NOW))
                .isEqualTo("job_conso_temp 2026-09-28 09:15:42 UTC");
    }
}
