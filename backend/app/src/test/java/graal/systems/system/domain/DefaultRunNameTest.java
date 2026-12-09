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
 * Le nom par defaut d'un run.
 *
 * <p>{@code s_system.run.name} et {@code s_system.workflow_run.name} sont <strong>NOT NULL</strong>
 * en base et <strong>facultatifs au contrat</strong>. Sans nom, le pilote R2DBC levait
 * {@code IllegalArgumentException: Value for parameter name must not be null}, rendu au client en
 * <strong>500 {@code UNKNOWN}</strong> (mesure du 2026-09-26, {@code POST /jobs/{id}/runs} sans
 * {@code name}). Un nom de run se deduit : on le fabrique au lieu de refuser l'appel.</p>
 */
class DefaultRunNameTest {

    private static final Instant NOW = Instant.parse("2026-09-28T09:15:42.913Z");

    @Test
    @DisplayName("le nom du job, puis l'instant UTC a la seconde")
    void theJobNameThenTheInstant() {
        assertThat(JobManager.defaultRunName("job_conso_temp", NOW))
                .isEqualTo("job_conso_temp 2026-09-28 09:15:42 UTC");
    }

    @Test
    @DisplayName("les sous-secondes sont tronquees, pas arrondies")
    void subSecondsAreTruncated() {
        assertThat(JobManager.defaultRunName("j", Instant.parse("2026-09-28T09:15:42.999Z")))
                .isEqualTo("j 2026-09-28 09:15:42 UTC");
    }

    @Test
    @DisplayName("un job sans nom donne quand meme un nom : la colonne est NOT NULL")
    void anUnnamedJobStillYieldsAName() {
        for (String vide : new String[]{null, "", "   "}) {
            assertThat(JobManager.defaultRunName(vide, NOW)).isEqualTo("run 2026-09-28 09:15:42 UTC");
        }
    }

    @Test
    @DisplayName("les espaces autour du nom du job ne fuient pas dans celui du run")
    void surroundingBlanksAreTrimmed() {
        assertThat(JobManager.defaultRunName("  job_conso_temp\t", NOW))
                .isEqualTo("job_conso_temp 2026-09-28 09:15:42 UTC");
    }
}
