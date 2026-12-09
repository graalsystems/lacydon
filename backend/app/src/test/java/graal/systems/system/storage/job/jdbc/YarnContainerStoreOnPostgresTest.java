package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.YarnContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code s_system.yarn_container} sur un vrai PostgreSQL (ADR 0105, lot H7, changelog
 * {@code job-updates-2026-11-01-yarn-container}) : un slot redemandé n'est pas réécrit, la lecture est bornée au
 * locataire et aux runs demandés.
 */
class YarnContainerStoreOnPostgresTest {

    static ReplicaTestDatabase db;
    static R2dbcYarnContainerRepositoryAdapterImpl store;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("yarn_container");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        store = new R2dbcYarnContainerRepositoryAdapterImpl(db.newDatabaseClient());
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    static YarnContainer container(String tenant, String run, String slot) {
        return new YarnContainer(tenant, run, "job-1", "application_1_1", slot, 2, 3500, 3884, "m",
                Instant.parse("2026-11-01T10:00:00Z"));
    }

    @Test
    @DisplayName("insertion idempotente par (run, slot) ; lecture bornée au locataire et aux runs")
    void idempotentAndScoped() {
        assertThat(store.insert(tenant("a"), List.of(container("a", "run-1", "c0"), container("a", "run-1", "c1"))).block()).isEqualTo(2L);
        assertThat(store.insert(tenant("a"), List.of(container("a", "run-1", "c1"), container("a", "run-1", "c2"))).block()).isEqualTo(1L);
        assertThat(store.insert(tenant("b"), List.of(container("b", "run-2", "c0"))).block()).isEqualTo(1L);
        List<YarnContainer> read = store.findByRuns(tenant("a"), List.of("run-1", "run-2")).collectList().block();
        assertThat(read).extracting(YarnContainer::slot).containsExactly("c0", "c1", "c2");
        assertThat(read.get(0)).extracting(YarnContainer::vcores, YarnContainer::podMemoryMb, YarnContainer::instanceType,
                YarnContainer::created).containsExactly(2, 3884L, "m", Instant.parse("2026-11-01T10:00:00Z"));
        assertThat(store.findByRuns(tenant("a"), List.of()).collectList().block()).isEmpty();
    }
}
