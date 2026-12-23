package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataStore;
import graal.systems.system.HeldSecrets;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Security review of 2026-11-14 (findings 1 and 2): the accounts of a managed store — read-only, and for Neo4j
 * Community the SINGLE account (superuser {@code neo4j}) — were sealed as ordinary ones: an identity that only
 * had {@code /secret/read} (Tenant Member, Tenant Developer) received them by citing their id in a job's secrets
 * ({@code unseal.properties} → {@code findSecretsByIds}), without {@code /datastore/read} or
 * {@code /datastore/edit}. They are now HELD: refused by all ordinary paths, even with the {@code /secret/read}
 * permission granted; only {@code internalOpenHeldSecret} (graal-api) opens them.
 */
class SecretManagerDataStoreHeldTest {

    private SecretRepositoryAdapter repository;
    private TenantSecretValues values;
    private RbacService rbac;
    private SecretManager manager;
    private final Tenant tenant = new Tenant();
    private Secret read;
    private Secret single;
    private Secret plain;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.repository = Mockito.mock(SecretRepositoryAdapter.class);
        this.values = Mockito.mock(TenantSecretValues.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.manager = new SecretManager(this.repository, new DefaultInstantFactory(), this.values, Mockito.mock(SearchOperationAdapter.class),
                Mockito.mock(QuotaManagerInputPort.class), this.rbac, Mockito.mock(BucketRepositoryAdapter.class));
        this.tenant.setId("energie-demo");

        DataStore qdrant = new DataStore();
        qdrant.setId("ds-qdrant");
        qdrant.setName("vectors");
        qdrant.setProjectId("project-1");
        this.read = DataStoreManager.readSecret(qdrant, "dummyReadKey");
        this.read.setId("read-1");
        DataStore neo4j = new DataStore();
        neo4j.setId("ds-neo4j");
        neo4j.setName("graph");
        // Neo4j Community: the single account is sealed under the write label (no read secret).
        this.single = DataStoreManager.writeSecret(neo4j, "motNeo4jDummy");
        this.single.setId("single-1");
        this.plain = new Secret();
        this.plain.setId("plain-1");
        this.plain.setLabels(Map.of());
        this.plain.setData("value");

        Map<String, Secret> rows = Map.of("read-1", this.read, "single-1", this.single, "plain-1", this.plain);
        Mockito.when(this.repository.findSecretById(any(), anyString())).thenAnswer(i -> Mono.justOrEmpty(rows.get((String) i.getArgument(1))));
        Mockito.when(this.repository.findSecretsByIds(any(), Mockito.anyList())).thenAnswer(i ->
                Flux.fromIterable((List<String>) i.getArgument(1)).mapNotNull(rows::get));
        // The /secret/read permission is GRANTED everywhere: this is the Tenant Developer's case.
        Mockito.when(this.rbac.hasPermission(any(Tenant.class), any(Object.class), eq(CommonActions.SECRET_READ))).thenReturn(Mono.just(true));
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        Mockito.when(this.values.open(any(), anyString(), anyString())).thenAnswer(i -> Mono.just((String) i.getArgument(2)));
    }

    private static void held(Throwable e) {
        assertThat(e).isInstanceOf(InternalException.class);
        assertThat(((InternalException) e).getError().getCode()).isEqualTo("SECRET_HELD");
    }

    @Test
    @DisplayName("the two secrets carry a HELD label, without the project label")
    void theyAreHeld() {
        assertThat(this.read.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_READ_LABEL);
        assertThat(this.single.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_WRITE_LABEL);
        assertThat(HeldSecrets.isHeld(this.read)).isTrue();
        assertThat(HeldSecrets.holder(this.read)).isEqualTo("read-only account of the managed data store ds-qdrant");
    }

    @Test
    @DisplayName("cited in a job's secrets (unseal.properties → findSecretsByIds) with /secret/read: SECRET_HELD, no value opened")
    void aJobCitingThemIsRefused() {
        StepVerifier.create(this.manager.findSecretsByIds(this.tenant, List.of("read-1")).collectList()).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.findSecretsByIds(this.tenant, List.of("plain-1", "single-1")).collectList())
                .verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        Mockito.verify(this.values, Mockito.never()).open(any(), eq("read-1"), anyString());
        Mockito.verify(this.values, Mockito.never()).open(any(), eq("single-1"), anyString());
    }

    @Test
    @DisplayName("GET /secrets/{id} (findSecretById) with /secret/read: SECRET_HELD; only internalOpenHeldSecret opens them")
    void onlyGraalApiOpensThem() {
        StepVerifier.create(this.manager.findSecretById(this.tenant, "read-1")).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.findSecretById(this.tenant, "single-1")).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.internalOpenHeldSecret(this.tenant, "read-1").map(Secret::getData))
                .expectNext(this.read.getData()).verifyComplete();
        StepVerifier.create(this.manager.internalOpenHeldSecret(this.tenant, "plain-1")).verifyComplete();
    }
}
