package graal.systems.core;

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

/** Logs outlive their organization: the reads of one start at its creation at the earliest. */
class TenantCreationTest {

    private static final Instant CREATED = Instant.parse("2026-03-01T00:00:00Z");

    @Test
    @DisplayName("the later of what is asked and the creation; nothing is bounded when the creation is unknown")
    void sinceItsCreation() {
        Tenant tenant = new Tenant();
        assertThat(tenant.sinceItsCreation(null)).isNull();
        assertThat(tenant.sinceItsCreation(CREATED)).isEqualTo(CREATED);

        tenant.setCreated(CREATED);
        assertThat(tenant.sinceItsCreation(null)).isEqualTo(CREATED);
        assertThat(tenant.sinceItsCreation(CREATED.minusSeconds(1))).isEqualTo(CREATED);
        assertThat(tenant.sinceItsCreation(CREATED.plusSeconds(1))).isEqualTo(CREATED.plusSeconds(1));
    }
}
