package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.ManagedSqlEngineSchedulerAdapter;
import graal.systems.system.domain.DataWarehouseManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code POST /datawarehouses/{id}/rotate} (ADR 0113, suite 3) dans le VRAI contexte : route, chaîne de sécurité, RBAC
 * seedé, gestionnaires d'erreurs. L'ordonnanceur des moteurs dédiés est remplacé le temps du test (aucun cluster) ; la
 * ligne de l'entrepôt est en base.
 *
 * <p>Prouvé : 202 et rotation demandée à l'ordonnanceur pour un Trino dédié {@code running} ; 403 sans
 * {@code /datawarehouse/edit} (rien demandé) ; 404 ; 400 {@code DATAWAREHOUSE_INVALID} (409 pendant un redémarrage) pour un entrepôt externe et pour
 * un moteur arrêté ; 501 {@code feature_disabled} quand la fonction est coupée par configuration, et quand le lac n'est
 * pas servi (refus de l'ordonnanceur).</p>
 */
class DataWarehouseRotateContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String DEDICATED = "rot-dedie";
    static final String EXTERNAL = "rot-externe";
    static final String HOST = "dw-0123456789abcdef0123456789abcdef01234567.equipe-data.svc";

    DataWarehouseManager manager;
    Object realScheduler;
    volatile String status = "running";
    volatile Mono<Void> rotation = Mono.empty();
    final List<String> rotated = new CopyOnWriteArrayList<>();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.datawarehouse(id, tenant_id, name, type, version, description, infrastructure_id, owner, created, updated, "
                        + "labels, metadata, options, username) values "
                        + "('" + DEDICATED + "', '" + TENANT_A + "', 'rot-dedie', 'managed', '483', 'rot', 'rot-infra', 'c7-user-a', now(), now(), "
                        + "'{}', '{}', '{\"type\":\"trino\",\"host\":\"" + HOST + "\",\"port\":8443,\"number_workers\":0}', 'graal_ro'), "
                        + "('" + EXTERNAL + "', '" + TENANT_A + "', 'rot-externe', 'external', 'unknown', 'rot', null, 'c7-user-a', now(), now(), "
                        + "'{}', '{}', '{\"type\":\"postgresql\",\"host\":\"pg.rot.test\",\"port\":5432,\"database\":\"rot\"}', 'rot') "
                        + "on conflict do nothing");
        this.manager = AopTestUtils.getUltimateTargetObject(this.context.getBean(DataWarehouseManager.class));
        this.realScheduler = ReflectionTestUtils.getField(this.manager, "managedSqlEngineSchedulerAdapter");
        ReflectionTestUtils.setField(this.manager, "managedSqlEngineSchedulerAdapter", new ManagedSqlEngineSchedulerAdapter() {
            @Override
            public String starburstUnavailable() {
                return "absent du banc";
            }

            @Override
            public Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse) {
                return Mono.empty();
            }

            @Override
            public Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String readOnlyPassword) {
                return Mono.just(dataWarehouse);
            }

            @Override
            public Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse) {
                return Mono.empty();
            }

            @Override
            public Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse) {
                return Mono.just(DataWarehouseRotateContextTest.this.status);
            }

            @Override
            public Mono<Void> rotate(Tenant tenant, DataWarehouse dataWarehouse, Mono<String> readOnlyPassword) {
                DataWarehouseRotateContextTest.this.rotated.add(tenant.getId() + "/" + dataWarehouse.getId());
                return DataWarehouseRotateContextTest.this.rotation;
            }
        });
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(this.manager, "managedSqlEngineSchedulerAdapter", this.realScheduler);
        this.manager.setEngineRotationEnabled(true);
        FullContext.sql("delete from s_system.datawarehouse where id in ('" + DEDICATED + "', '" + EXTERNAL + "')");
    }

    private EntityExchangeResult<String> rotate(String subject, String id) {
        return this.client.post().uri("/api/v1/datawarehouses/" + id + "/rotate").accept(MediaType.ALL)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject)).header("X-Tenant", TENANT_A)
                .exchange().expectBody(String.class).returnResult();
    }

    private static void assertStatus(EntityExchangeResult<String> result, int expected) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(expected);
    }

    @Test
    @DisplayName("Trino dédié running : 202, rotation demandée à l'ordonnanceur pour CET entrepôt de CE locataire")
    void aRunningDedicatedTrinoIsRotated() {
        assertStatus(rotate("sub-a", DEDICATED), 202);
        assertThat(this.rotated).containsExactly(TENANT_A + "/" + DEDICATED);
    }

    @Test
    @DisplayName("sans /datawarehouse/edit : 403, rien n'est demandé ; entrepôt inconnu : 404")
    void refusals() {
        assertStatus(rotate("sub-c", DEDICATED), 403);
        assertStatus(rotate("sub-a", "rot-inconnu"), 404);
        assertThat(this.rotated).isEmpty();
    }

    @Test
    @DisplayName("400 DATAWAREHOUSE_INVALID : un entrepôt externe, un moteur arrêté ou inconnu ; 409 pendant qu'il redémarre")
    void notADedicatedTrinoOrNotRunning() {
        EntityExchangeResult<String> external = rotate("sub-a", EXTERNAL);
        assertStatus(external, 400);
        assertThat(external.getResponseBody()).contains("DATAWAREHOUSE_INVALID").contains("dedicated trino");
        for (String other : List.of("stopped", "unknown")) {
            this.status = other;
            EntityExchangeResult<String> notRunning = rotate("sub-a", DEDICATED);
            assertStatus(notRunning, 400);
            assertThat(notRunning.getResponseBody()).contains("DATAWAREHOUSE_INVALID").contains("running");
        }
        // Mesuré en prod le 2026-11-11 : un second /rotate juste après le premier voit le moteur « starting ».
        this.status = "starting";
        EntityExchangeResult<String> restarting = rotate("sub-a", DEDICATED);
        assertStatus(restarting, 409);
        assertThat(restarting.getResponseBody()).contains("DATAWAREHOUSE_ROTATION_IN_PROGRESS");
        assertThat(this.rotated).isEmpty();
    }

    @Test
    @DisplayName("501 feature_disabled : fonction coupée par configuration (avant tout), lac non servi par la plateforme")
    void featureDisabled() {
        this.manager.setEngineRotationEnabled(false);
        EntityExchangeResult<String> off = rotate("sub-a", DEDICATED);
        assertStatus(off, 501);
        assertThat(off.getResponseBody()).contains("feature_disabled").contains("datawarehouse.engine-rotation");
        assertThat(this.rotated).isEmpty();

        this.manager.setEngineRotationEnabled(true);
        this.rotation = Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.trino-iceberg"));
        EntityExchangeResult<String> noLake = rotate("sub-a", DEDICATED);
        assertStatus(noLake, 501);
        assertThat(noLake.getResponseBody()).contains("datawarehouse.trino-iceberg");
    }
}
