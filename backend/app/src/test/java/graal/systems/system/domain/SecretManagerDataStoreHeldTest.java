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
 * Revue de sécurité du 2026-11-14 (constats 1 et 2) : les comptes d'un magasin géré — lecture seule, et pour Neo4j
 * Community le compte UNIQUE (superutilisateur {@code neo4j}) — étaient scellés ordinaires : une identité qui n'avait que
 * {@code /secret/read} (Tenant Member, Tenant Developer) les recevait en citant leur id dans les secrets d'un job
 * ({@code unseal.properties} → {@code findSecretsByIds}), sans {@code /datastore/read} ni {@code /datastore/edit}. Ils sont
 * désormais TENUS : refusés par tous les chemins ordinaires, même avec le droit {@code /secret/read} accordé ; seul
 * {@code internalOpenHeldSecret} (graal-api) les ouvre.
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
        qdrant.setName("vecteurs");
        qdrant.setProjectId("projet-1");
        this.read = DataStoreManager.readSecret(qdrant, "cleLectureFactice");
        this.read.setId("read-1");
        DataStore neo4j = new DataStore();
        neo4j.setId("ds-neo4j");
        neo4j.setName("graphe");
        // Neo4j Community : le compte unique est scellé sous le label d'écriture (aucun secret de lecture).
        this.single = DataStoreManager.writeSecret(neo4j, "motNeo4jFactice");
        this.single.setId("single-1");
        this.plain = new Secret();
        this.plain.setId("plain-1");
        this.plain.setLabels(Map.of());
        this.plain.setData("valeur");

        Map<String, Secret> rows = Map.of("read-1", this.read, "single-1", this.single, "plain-1", this.plain);
        Mockito.when(this.repository.findSecretById(any(), anyString())).thenAnswer(i -> Mono.justOrEmpty(rows.get((String) i.getArgument(1))));
        Mockito.when(this.repository.findSecretsByIds(any(), Mockito.anyList())).thenAnswer(i ->
                Flux.fromIterable((List<String>) i.getArgument(1)).mapNotNull(rows::get));
        // Le droit /secret/read est ACCORDÉ partout : c'est le cas du Tenant Developer.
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
    @DisplayName("les deux secrets portent un label TENU, sans le label du projet")
    void theyAreHeld() {
        assertThat(this.read.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_READ_LABEL);
        assertThat(this.single.getLabels()).containsOnlyKeys(HeldSecrets.DATASTORE_WRITE_LABEL);
        assertThat(HeldSecrets.isHeld(this.read)).isTrue();
        assertThat(HeldSecrets.holder(this.read)).isEqualTo("read-only account of the managed data store ds-qdrant");
    }

    @Test
    @DisplayName("cités dans les secrets d'un job (unseal.properties → findSecretsByIds) avec /secret/read : SECRET_HELD, aucune valeur ouverte")
    void aJobCitingThemIsRefused() {
        StepVerifier.create(this.manager.findSecretsByIds(this.tenant, List.of("read-1")).collectList()).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.findSecretsByIds(this.tenant, List.of("plain-1", "single-1")).collectList())
                .verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        Mockito.verify(this.values, Mockito.never()).open(any(), eq("read-1"), anyString());
        Mockito.verify(this.values, Mockito.never()).open(any(), eq("single-1"), anyString());
    }

    @Test
    @DisplayName("GET /secrets/{id} (findSecretById) avec /secret/read : SECRET_HELD ; seul internalOpenHeldSecret les ouvre")
    void onlyGraalApiOpensThem() {
        StepVerifier.create(this.manager.findSecretById(this.tenant, "read-1")).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.findSecretById(this.tenant, "single-1")).verifyErrorSatisfies(SecretManagerDataStoreHeldTest::held);
        StepVerifier.create(this.manager.internalOpenHeldSecret(this.tenant, "read-1").map(Secret::getData))
                .expectNext(this.read.getData()).verifyComplete();
        StepVerifier.create(this.manager.internalOpenHeldSecret(this.tenant, "plain-1")).verifyComplete();
    }
}
