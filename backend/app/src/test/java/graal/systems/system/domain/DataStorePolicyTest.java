package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.adapter.DataStoreEnginePolicyRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.scheduler.k8s.QdrantEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * La réplication bornée par la plateforme (ADR 0120 §3, décisions D3, D4) : résolution locataire puis défaut puis code,
 * bornes d'une politique (capacité du moteur, 2 refusé pour OpenSearch), demande d'un utilisateur, BYOL de Neo4j
 * Enterprise (attestation : qui, quand), écriture réservée à l'administrateur de la PLATEFORME, corps lu après le droit.
 */
class DataStorePolicyTest {

    private DataStoreEnginePolicyRepositoryAdapter repository;
    private RbacService rbac;
    private TenantRegistryAdapter tenants;
    private DataStorePolicyManager manager;
    private final List<DataStoreEnginePolicy> rows = new ArrayList<>();

    @BeforeEach
    void before() {
        this.repository = Mockito.mock(DataStoreEnginePolicyRepositoryAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        Mockito.when(this.repository.findPolicies(any())).thenAnswer(i -> Flux.fromIterable(this.rows));
        Mockito.when(this.repository.savePolicy(any())).thenAnswer(i -> {
            DataStoreEnginePolicy p = i.getArgument(0);
            this.rows.removeIf(r -> r.getEngine().equals(p.getEngine()) && java.util.Objects.equals(r.getTenantId(), p.getTenantId()));
            this.rows.add(p);
            return Mono.just(p);
        });
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        Tenant energie = new Tenant();
        energie.setId("energie-demo");
        Mockito.when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(energie));
        Mockito.when(this.tenants.findTenantById("inconnu")).thenReturn(Mono.empty());
        this.manager = new DataStorePolicyManager(this.repository,
                DataStoreEngineRegistry.of(List.of(new QdrantEngine(DataStoreManagerTest.IMAGE, true))), this.rbac, this.tenants,
                new DefaultInstantFactory());
        for (String engine : DataStoreEngines.ENGINES) {
            this.rows.add(DataStoreEngines.defaultPolicy(engine));
        }
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private static DataStoreEnginePolicy policy(Integer min, Integer max, Integer def, Integer copies, String... editions) {
        DataStoreEnginePolicy p = new DataStoreEnginePolicy();
        p.setMinReplicas(min);
        p.setMaxReplicas(max);
        p.setDefaultReplicas(def);
        p.setMaxCopies(copies);
        p.setEditions(new ArrayList<>(List.of(editions)));
        return p;
    }

    private static <T> Mono<T> asPlatformAdmin(Mono<T> mono) {
        User user = new User();
        user.setId("vincent");
        InternalAuthentication a = new InternalAuthentication("graal-admin", AuthenticationType.USER, user, "vincent", List.of(), true, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(a));
    }

    private static void invalid(Runnable call, String field) {
        assertThatThrownBy(call::run).isInstanceOf(InternalException.class).hasMessageContaining("DATASTORE_INVALID").hasMessageContaining(field);
    }

    @Test
    @DisplayName("les défauts de la décision D4 : qdrant 1..5 défaut 1 copies ≤ 3, opensearch 1..5, neo4j 1..1 community, milvus 1..1")
    void defaults() {
        StepVerifier.create(this.manager.findEngines(tenant("energie-demo")).collectList())
                .assertNext(all -> {
                    assertThat(all).extracting(DataStoreEnginePolicy::getEngine).containsExactly("neo4j", "milvus", "qdrant", "opensearch", "ecphoria");
                    DataStoreEnginePolicy qdrant = all.get(2);
                    assertThat(qdrant.getMinReplicas()).isEqualTo(1);
                    assertThat(qdrant.getMaxReplicas()).isEqualTo(5);
                    assertThat(qdrant.getDefaultReplicas()).isEqualTo(1);
                    assertThat(qdrant.getMaxCopies()).isEqualTo(3);
                    assertThat(qdrant.getScope()).isEqualTo("default");
                    assertThat(qdrant.getFamily()).isEqualTo("vector");
                    assertThat(qdrant.getAvailable()).isTrue();
                    assertThat(all.get(3).getCapability().getForbiddenReplicas()).containsExactly(2);
                    // Ecphoria : famille search, 1..5 répliques (2 refusé : pas de quorum Raft), une copie.
                    DataStoreEnginePolicy ecphoria = all.get(4);
                    assertThat(ecphoria.getFamily()).isEqualTo("search");
                    assertThat(ecphoria.getMaxReplicas()).isEqualTo(5);
                    assertThat(ecphoria.getMaxCopies()).isEqualTo(1);
                    assertThat(ecphoria.getCapability().getForbiddenReplicas()).containsExactly(2);
                    assertThat(ecphoria.getCapability().isCopies()).isFalse();
                    assertThat(all.get(0).getEditions()).containsExactly("community");
                    assertThat(all.get(0).getMaxReplicas()).isEqualTo(1);
                    assertThat(all.get(1).getMaxReplicas()).isEqualTo(1);
                    // Neo4j, Milvus, OpenSearch : connus, sans implémentation (lot 2) — indisponibles, motif dit.
                    assertThat(all.get(0).getAvailable()).isFalse();
                    assertThat(all.get(0).getUnavailableReason()).isEqualTo(DataStoreEngineRegistry.NOT_IMPLEMENTED);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("lot 9 : capability.scale_down vrai pour Qdrant, OpenSearch, Neo4j (Enterprise) SEULEMENT si le drapeau d'exécution l'est")
    void scaleDownFollowsTheFlag() {
        StepVerifier.create(this.manager.findEngines(tenant("energie-demo")).collectList())
                .assertNext(all -> assertThat(all).allSatisfy(p -> assertThat(p.getCapability().isScaleDown()).isFalse()))
                .verifyComplete();
        this.manager.setScaleDownEnabled(true);
        StepVerifier.create(this.manager.findEngines(tenant("energie-demo")).collectList())
                .assertNext(all -> assertThat(all).extracting(p -> p.getEngine() + "=" + p.getCapability().isScaleDown())
                        .containsExactly("neo4j=true", "milvus=false", "qdrant=true", "opensearch=true", "ecphoria=false"))
                .verifyComplete();
        assertThat(DataStoreEngines.capability("neo4j", "community").isScaleDown()).isFalse();
        assertThat(DataStoreEngines.capability("neo4j", "enterprise").isScaleDown()).isTrue();
    }

    @Test
    @DisplayName("résolution : la ligne du locataire, sinon le défaut, sinon celui du code")
    void resolution() {
        DataStoreEnginePolicy own = policy(1, 3, 3, 2);
        own.setEngine("qdrant");
        own.setTenantId("energie-demo");
        DataStoreEnginePolicy fallback = DataStoreEngines.defaultPolicy("qdrant");
        assertThat(DataStorePolicies.effective("qdrant", "energie-demo", List.of(fallback, own)).getMaxReplicas()).isEqualTo(3);
        assertThat(DataStorePolicies.effective("qdrant", "energie-demo", List.of(fallback, own)).getScope()).isEqualTo("tenant");
        assertThat(DataStorePolicies.effective("qdrant", "autre", List.of(fallback, own)).getMaxReplicas()).isEqualTo(5);
        assertThat(DataStorePolicies.effective("qdrant", "autre", List.of(fallback, own)).getScope()).isEqualTo("default");
        assertThat(DataStorePolicies.effective("qdrant", "autre", List.of()).getMaxReplicas()).isEqualTo(5);
    }

    @Test
    @DisplayName("bornes d'une politique : capacité du moteur, min ≤ défaut ≤ max, copies ≤ max, éditions connues, défaut admis par le moteur")
    void policyBounds() {
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(1, 8, 1, 1)), "max_replicas must be at most 7");
        invalid(() -> DataStorePolicies.validatePolicy("milvus", policy(1, 3, 1, 1)), "max_replicas must be at most 1");
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(0, 3, 1, 1)), "min_replicas");
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(3, 2, 3, 1)), "max_replicas must be at least min_replicas");
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(1, 3, 4, 1)), "default_replicas");
        invalid(() -> DataStorePolicies.validatePolicy("opensearch", policy(1, 5, 2, 1)), "default_replicas can not be 2");
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(1, 3, 1, 4)), "max_copies");
        invalid(() -> DataStorePolicies.validatePolicy("qdrant", policy(1, 3, 1, 1, "enterprise")), "editions");
        invalid(() -> DataStorePolicies.validatePolicy("neo4j", policy(1, 3, 1, 1, "platinum")), "editions");
        DataStoreEnginePolicy ok = DataStorePolicies.validatePolicy("opensearch", policy(1, 5, 3, 3));
        assertThat(ok.getEnabled()).isTrue();
        assertThat(DataStorePolicies.validatePolicy("neo4j", policy(null, null, null, null)).getEditions()).containsExactly("community");
    }

    private static DataStore request(String engine, Integer replicas, Integer copies) {
        DataStore d = new DataStore();
        d.setEngine(engine);
        d.setReplication(new DataStoreReplication(replicas, copies));
        return d;
    }

    @Test
    @DisplayName("demande : min ≤ replicas ≤ min(max, capacité), 2 refusé pour OpenSearch, copies ≤ replicas, Community sans réplication")
    void requestBounds() {
        DataStoreEnginePolicy opensearch = DataStorePolicies.validatePolicy("opensearch", policy(1, 5, 1, 3));
        invalid(() -> DataStorePolicies.validateRequest(request("opensearch", 2, 1), opensearch, null), "replication.replicas can not be 2");
        DataStore three = request("opensearch", 3, 2);
        DataStorePolicies.validateRequest(three, opensearch, null);
        assertThat(three.getReplication()).isEqualTo(new DataStoreReplication(3, 2));

        DataStoreEnginePolicy neo4j = DataStorePolicies.validatePolicy("neo4j", policy(1, 7, 1, 3, "community", "enterprise"));
        invalid(() -> DataStorePolicies.validateRequest(request("neo4j", 3, 1), neo4j, "community"), "replication.replicas must be between 1 and 1");
        DataStore enterprise = request("neo4j", 3, 3);
        DataStorePolicies.validateRequest(enterprise, neo4j, "enterprise");
        assertThat(enterprise.getReplication().getReplicas()).isEqualTo(3);
        invalid(() -> DataStorePolicies.validateRequest(request("neo4j", 1, 1), DataStoreEngines.defaultPolicy("neo4j"), "enterprise"),
                "options.edition enterprise is not allowed");
    }

    @Test
    @DisplayName("écrire une politique : administrateur de la PLATEFORME seul, 403 AVANT la lecture du corps")
    void platformOnly() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        Mono<DataStoreEnginePolicy> body = Mono.error(new AssertionError("corps lu avant le droit"));
        StepVerifier.create(this.manager.setDefault("qdrant", body)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        StepVerifier.create(this.manager.setForTenant("energie-demo", "qdrant", body)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant")).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        Mockito.verify(this.repository, Mockito.never()).savePolicy(any());
    }

    @Test
    @DisplayName("surcharge d'un locataire : prise en compte pour lui seul ; le défaut ne porte ni licence ni enterprise ; moteur inconnu : 400")
    void tenantOverride() {
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("energie-demo", "qdrant", Mono.just(policy(1, 3, 3, 2)))))
                .assertNext(p -> {
                    assertThat(p.getScope()).isEqualTo("tenant");
                    assertThat(p.getMaxReplicas()).isEqualTo(3);
                    assertThat(p.getDefaultReplicas()).isEqualTo(3);
                })
                .verifyComplete();
        StepVerifier.create(this.manager.effective(tenant("autre"), "qdrant")).assertNext(p -> assertThat(p.getMaxReplicas()).isEqualTo(5)).verifyComplete();
        DataStoreEnginePolicy withLicence = policy(1, 1, 1, 1);
        withLicence.setLicenceReference("LIC-1");
        StepVerifier.create(asPlatformAdmin(this.manager.setDefault("neo4j", Mono.just(withLicence))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("licence_reference is attested per tenant"));
        StepVerifier.create(asPlatformAdmin(this.manager.setDefault("cassandra", Mono.just(policy(1, 1, 1, 1)))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("engine must be one of"));
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("inconnu", "qdrant", Mono.just(policy(1, 1, 1, 1)))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("TENANT_NOT_FOUND"));
    }

    @Test
    @DisplayName("BYOL Neo4j Enterprise : enterprise exige une licence ; posée, elle est ATTESTÉE (qui, quand)")
    void byol() {
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("energie-demo", "neo4j", Mono.just(policy(1, 7, 3, 3, "community", "enterprise")))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("enterprise needs a licence_reference"));
        DataStoreEnginePolicy byol = policy(1, 7, 3, 3, "community", "enterprise");
        byol.setLicenceReference("NEO4J-ENT-2026-042");
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("energie-demo", "neo4j", Mono.just(byol))))
                .assertNext(p -> {
                    assertThat(p.licenceAttested()).isTrue();
                    assertThat(p.getLicenceAttestedBy()).isEqualTo("vincent");
                    assertThat(p.getEditions()).containsExactly("community", "enterprise");
                })
                .verifyComplete();
        ArgumentCaptor<DataStoreEnginePolicy> saved = ArgumentCaptor.forClass(DataStoreEnginePolicy.class);
        Mockito.verify(this.repository, Mockito.atLeastOnce()).savePolicy(saved.capture());
        assertThat(saved.getValue().getTenantId()).isEqualTo("energie-demo");
        assertThat(saved.getValue().getLicenceAttestedAt()).isNotNull();
    }

    @Test
    @DisplayName("retirer la surcharge d'un locataire qui n'en a pas : 404 DATASTORE_ENGINE_POLICY_NOT_FOUND")
    void deleteMissing() {
        Mockito.when(this.repository.deleteTenantPolicy(eq("energie-demo"), anyString())).thenReturn(Mono.just(false));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant"))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATASTORE_ENGINE_POLICY_NOT_FOUND"));
        Mockito.when(this.repository.deleteTenantPolicy(eq("energie-demo"), anyString())).thenReturn(Mono.just(true));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant")).verifyComplete();
    }
}
