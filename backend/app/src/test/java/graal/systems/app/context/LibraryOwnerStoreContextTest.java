package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.LibraryOwnerRepositoryAdapter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code s_system.library_owner} (debt 59) against the real migrated database: write, reread, replay, forget. */
class LibraryOwnerStoreContextTest extends FullContextTest {

    @Test
    void recordFindReplayForget() {
        LibraryOwnerRepositoryAdapter owners = this.context.getBean(LibraryOwnerRepositoryAdapter.class);
        String library = UUID.randomUUID().toString();
        String tenant = FullContext.TENANT_A;

        owners.recordOwner(tenant, library, "carole", Instant.now()).block();
        assertThat(owners.findOwner(tenant, library).block()).isEqualTo("carole");
        // replay: the first owner remains
        owners.recordOwner(tenant, library, "bob", Instant.now()).block();
        assertThat(owners.findOwner(tenant, library).block()).isEqualTo("carole");
        // isolated by tenant
        assertThat(owners.findOwner(FullContext.TENANT_B, library).block()).isNull();

        owners.forget(tenant, library).block();
        assertThat(owners.findOwner(tenant, library).block()).isNull();
    }
}
