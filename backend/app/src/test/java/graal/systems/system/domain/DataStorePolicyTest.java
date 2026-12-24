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
 * Replication bounded by the platform (ADR 0120 §3, decisions D3, D4): tenant then default then code resolution,
 * bounds of a policy (engine capacity, 2 refused for OpenSearch), a user's request, BYOL of Neo4j
 * Enterprise (attestation: who, when), write reserved to the PLATFORM administrator, body read after the
 * permission.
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
        Tenant energy = new Tenant();
        energy.setId("energie-demo");
        Mockito.when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(energy));
        Mockito.when(this.tenants.findTenantById("unknown")).thenReturn(Mono.empty());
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
    @DisplayName("the defaults of decision D4: qdrant 1..5 default 1 copies ≤ 3, opensearch 1..5, neo4j 1..1 community, milvus 1..1")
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
                    // Ecphoria: search family, 1..5 replicas (2 refused: no Raft quorum), one copy.
                    DataStoreEnginePolicy ecphoria = all.get(4);
                    assertThat(ecphoria.getFamily()).isEqualTo("search");
                    assertThat(ecphoria.getMaxReplicas()).isEqualTo(5);
                    assertThat(ecphoria.getMaxCopies()).isEqualTo(1);
                    assertThat(ecphoria.getCapability().getForbiddenReplicas()).containsExactly(2);
                    assertThat(ecphoria.getCapability().isCopies()).isFalse();
                    assertThat(all.get(0).getEditions()).containsExactly("community");
                    assertThat(all.get(0).getMaxReplicas()).isEqualTo(1);
                    assertThat(all.get(1).getMaxReplicas()).isEqualTo(1);
                    // Neo4j, Milvus, OpenSearch: known, without implementation (lot 2) — unavailable, reason stated.
                    assertThat(all.get(0).getAvailable()).isFalse();
                    assertThat(all.get(0).getUnavailableReason()).isEqualTo(DataStoreEngineRegistry.NOT_IMPLEMENTED);
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("lot 9: capability.scale_down true for Qdrant, OpenSearch, Neo4j (Enterprise) ONLY if the runtime flag is")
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
    @DisplayName("resolution: the tenant's row, otherwise the default, otherwise the one in code")
    void resolution() {
        DataStoreEnginePolicy own = policy(1, 3, 3, 2);
        own.setEngine("qdrant");
        own.setTenantId("energie-demo");
        DataStoreEnginePolicy fallback = DataStoreEngines.defaultPolicy("qdrant");
        assertThat(DataStorePolicies.effective("qdrant", "energie-demo", List.of(fallback, own)).getMaxReplicas()).isEqualTo(3);
        assertThat(DataStorePolicies.effective("qdrant", "energie-demo", List.of(fallback, own)).getScope()).isEqualTo("tenant");
        assertThat(DataStorePolicies.effective("qdrant", "other", List.of(fallback, own)).getMaxReplicas()).isEqualTo(5);
        assertThat(DataStorePolicies.effective("qdrant", "other", List.of(fallback, own)).getScope()).isEqualTo("default");
        assertThat(DataStorePolicies.effective("qdrant", "other", List.of()).getMaxReplicas()).isEqualTo(5);
    }

    @Test
    @DisplayName("bounds of a policy: engine capacity, min ≤ default ≤ max, copies ≤ max, known editions, default accepted by the engine")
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
    @DisplayName("request: min ≤ replicas ≤ min(max, capacity), 2 refused for OpenSearch, copies ≤ replicas, Community without replication")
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
    @DisplayName("writing a policy: PLATFORM administrator only, 403 BEFORE the body is read")
    void platformOnly() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        Mono<DataStoreEnginePolicy> body = Mono.error(new AssertionError("body read before the permission"));
        StepVerifier.create(this.manager.setDefault("qdrant", body)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        StepVerifier.create(this.manager.setForTenant("energie-demo", "qdrant", body)).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant")).verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED"));
        Mockito.verify(this.repository, Mockito.never()).savePolicy(any());
    }

    @Test
    @DisplayName("a tenant override: applies to that tenant only; the default carries neither license nor enterprise; unknown engine: 400")
    void tenantOverride() {
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("energie-demo", "qdrant", Mono.just(policy(1, 3, 3, 2)))))
                .assertNext(p -> {
                    assertThat(p.getScope()).isEqualTo("tenant");
                    assertThat(p.getMaxReplicas()).isEqualTo(3);
                    assertThat(p.getDefaultReplicas()).isEqualTo(3);
                })
                .verifyComplete();
        StepVerifier.create(this.manager.effective(tenant("other"), "qdrant")).assertNext(p -> assertThat(p.getMaxReplicas()).isEqualTo(5)).verifyComplete();
        DataStoreEnginePolicy withLicence = policy(1, 1, 1, 1);
        withLicence.setLicenceReference("LIC-1");
        StepVerifier.create(asPlatformAdmin(this.manager.setDefault("neo4j", Mono.just(withLicence))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("licence_reference is attested per tenant"));
        StepVerifier.create(asPlatformAdmin(this.manager.setDefault("cassandra", Mono.just(policy(1, 1, 1, 1)))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("engine must be one of"));
        StepVerifier.create(asPlatformAdmin(this.manager.setForTenant("unknown", "qdrant", Mono.just(policy(1, 1, 1, 1)))))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("TENANT_NOT_FOUND"));
    }

    @Test
    @DisplayName("BYOL Neo4j Enterprise: enterprise requires a license; once set, it is ATTESTED (who, when)")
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
    @DisplayName("removing the override of a tenant that has none: 404 DATASTORE_ENGINE_POLICY_NOT_FOUND")
    void deleteMissing() {
        Mockito.when(this.repository.deleteTenantPolicy(eq("energie-demo"), anyString())).thenReturn(Mono.just(false));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant"))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("DATASTORE_ENGINE_POLICY_NOT_FOUND"));
        Mockito.when(this.repository.deleteTenantPolicy(eq("energie-demo"), anyString())).thenReturn(Mono.just(true));
        StepVerifier.create(this.manager.deleteForTenant("energie-demo", "qdrant")).verifyComplete();
    }
}
