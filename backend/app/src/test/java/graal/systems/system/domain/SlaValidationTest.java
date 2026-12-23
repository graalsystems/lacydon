package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Sla;
import graal.systems.system.StandardErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

/** The bounds of the service commitment: a 400 refusal with an explicit code (lot L5, 2026-10-21). */
class SlaValidationTest {

    private static Sla sla(Long a, Double f, Double t) {
        Sla s = new Sla();
        s.setMaxAgeSeconds(a);
        s.setSlowFactor(f);
        s.setTimeoutFraction(t);
        return s;
    }

    @Test
    @DisplayName("values absent or within bounds: accepted")
    void accepted() {
        assertThat(SlaValidation.check(null, StandardErrorCodes.JOB_INVALID)).isNull();
        assertThat(SlaValidation.check(sla(null, null, null), StandardErrorCodes.JOB_INVALID)).isNull();
        assertThat(SlaValidation.check(sla(1L, 1.0, 1.0), StandardErrorCodes.JOB_INVALID)).isNull();
        assertThat(SlaValidation.check(sla(86400L, 100.0, 0.01), StandardErrorCodes.WORKFLOW_INVALID)).isNull();
    }

    @Test
    @DisplayName("out of bounds: refused with the code of the object type")
    void refused() {
        assertThat(SlaValidation.check(sla(0L, null, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(-5L, null, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(SlaValidation.MAX_AGE_SECONDS_LIMIT + 1, null, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(null, 0.5, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(null, 101.0, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(null, Double.NaN, null), StandardErrorCodes.JOB_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(null, null, 0.0), StandardErrorCodes.WORKFLOW_INVALID)).isNotNull();
        assertThat(SlaValidation.check(sla(null, null, 1.5), StandardErrorCodes.WORKFLOW_INVALID)).isNotNull();
        StepVerifier.create(SlaValidation.verify(sla(0L, null, null), StandardErrorCodes.WORKFLOW_INVALID))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("max_age_seconds")).verify();
        StepVerifier.create(SlaValidation.verify(sla(10L, null, null), StandardErrorCodes.JOB_INVALID)).verifyComplete();
    }
}
