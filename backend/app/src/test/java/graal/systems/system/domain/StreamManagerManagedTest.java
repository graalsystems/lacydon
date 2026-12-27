package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Quotas;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.ExternalKafkaOptions;
import graal.systems.system.KafkaOptions;
import graal.systems.system.PulsarOptions;
import graal.systems.system.Stream;
import graal.systems.system.StreamInspection;
import graal.systems.system.adapter.FirewallRegistryAdapter;
import graal.systems.system.adapter.PaymentMethodRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.adapter.StreamInspectorAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.StreamSchedulerAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuples;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * The MANAGED Kafka and Pulsar streams no longer answer 501 (debts 53 and 57, 2026-10-19): the domain prepares
 * the stream (image, instance type) BEFORE any write, writes it, has it deployed by the scheduler,
 * deletes it with its cluster objects. A multi-node stream remains at 501 (only one is served), and a
 * refusal from the cluster leaves no row behind it.
 */
class StreamManagerManagedTest {

    private final StreamRepositoryAdapter repository = Mockito.mock(StreamRepositoryAdapter.class);
    private final InstantFactory clock = Mockito.mock(InstantFactory.class);
    private final SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
    private final QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
    private final StreamSchedulerAdapter scheduler = Mockito.mock(StreamSchedulerAdapter.class);
    private final RbacService rbac = Mockito.mock(RbacService.class);
    private final SharedPublicUrlsUtils urls = Mockito.mock(SharedPublicUrlsUtils.class);
    private final UsageRepositoryAdapter usages = Mockito.mock(UsageRepositoryAdapter.class);
    private final SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
    private final PaymentMethodRepositoryAdapter payments = Mockito.mock(PaymentMethodRepositoryAdapter.class);
    private final FirewallRegistryAdapter firewall = Mockito.mock(FirewallRegistryAdapter.class);
    private final StreamManager manager = new StreamManager(this.repository, this.clock, this.search, this.quotas,
            this.scheduler, this.rbac, this.urls, this.usages, this.secrets, this.payments, this.firewall);
    private final Tenant tenant = tenant();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void stubs() {
        Mockito.when(this.clock.now()).thenReturn(Instant.parse("2026-10-19T08:00:00Z"));
        Mockito.when(this.rbac.doIfPermission(any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.<Mono<Object>>any())).thenAnswer(inv -> inv.getArgument(4));
        // ADR 0096: creating goes through DataResourceRights (tenant, or attached project).
        Mockito.when(this.rbac.doIfAnyPermissions(any(), ArgumentMatchers.anyList(), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(inv -> inv.getArgument(2));
        Mockito.when(this.rbac.hasPermission(any(), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class))).thenReturn(Mono.just(true));
        // no identity of these streams administers the tenant
        Mockito.when(this.rbac.hasPermission(any(), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString())).thenReturn(Mono.just(false));
        Mockito.when(this.rbac.assignForCurrentUser(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.rbac.forgetResource(any(), any(), any())).thenReturn(Mono.just(1L));
        Mockito.when(this.firewall.findFirewallRules("energie-demo")).thenReturn(Flux.empty());
        Mockito.when(this.quotas.canUpdateQuota(any(), eq(Quotas.STREAMS_MAX), eq(1))).thenReturn(Mono.just(Tuples.of(true, 0, 1, 10)));
        Mockito.when(this.quotas.incrementOrDecrementValueForQuota(any(), eq(Quotas.STREAMS_MAX), any())).thenReturn(Mono.just(1));
        Mockito.when(this.search.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.search.delete(any(Tenant.class), any())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.createSecret(any(), any())).thenAnswer(inv -> {
            Secret s = inv.getArgument(1);
            s.setId("secret-1");
            return Mono.just(s);
        });
        Mockito.when(this.repository.createStream(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.repository.deleteStream(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.usages.createUsage(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.scheduler.prepare(any(), any())).thenAnswer(inv -> {
            Stream s = inv.getArgument(1);
            s.setVersion(s.getOptions() instanceof KafkaOptions ? "4.3.2" : "4.0.14");
            return Mono.empty();
        });
        Mockito.when(this.scheduler.create(any(), any(), any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.scheduler.delete(any(), any())).thenReturn(Mono.empty());
    }

    private <T> Mono<T> asUser(Mono<T> mono) {
        User user = new User();
        user.setId("claire");
        InternalAuthentication auth = new InternalAuthentication("energie-demo", AuthenticationType.USER, user, "claire",
                List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth));
    }

    private static Stream managed(String engine) {
        Stream stream = new Stream();
        stream.setName("flux-" + engine);
        stream.setType(StreamManager.MANAGED);
        stream.setIdentityId("idn-claire");
        stream.setInfrastructureId("infra-1");
        if ("kafka".equals(engine)) {
            KafkaOptions o = new KafkaOptions();
            o.setBrokerInstanceType("Standard_General_G4_v1");
            stream.setOptions(o);
        } else {
            PulsarOptions o = new PulsarOptions();
            o.setBrokerInstanceType("Standard_General_G4_v1");
            stream.setOptions(o);
        }
        return stream;
    }

    @ParameterizedTest(name = "{0}: prepared, written, deployed — no 501")
    @ValueSource(strings = {"kafka", "pulsar"})
    void aManagedStreamIsDeployed(String engine) {
        Stream stream = managed(engine);
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, stream)))
                .assertNext(created -> {
                    assertThat(created.getId()).isNotBlank();
                    assertThat(created.getOwner()).isEqualTo("claire");
                    assertThat(created.getVersion()).isEqualTo("kafka".equals(engine) ? "4.3.2" : "4.0.14");
                })
                .verifyComplete();
        InOrder order = Mockito.inOrder(this.scheduler, this.secrets, this.repository, this.quotas);
        order.verify(this.scheduler).prepare(this.tenant, stream);
        order.verify(this.secrets).createSecret(eq(this.tenant), any());
        order.verify(this.repository).createStream(this.tenant, stream);
        order.verify(this.scheduler).create(eq(this.tenant), eq(stream), any(), any());
        order.verify(this.quotas).incrementOrDecrementValueForQuota(this.tenant, Quotas.STREAMS_MAX, 1);
        Mockito.verify(this.rbac).assignForCurrentUser(eq(this.tenant), any(), any(), eq(stream.getId()));
    }

    @ParameterizedTest(name = "{0}: refused at preparation (image absent) → nothing is written")
    @ValueSource(strings = {"kafka", "pulsar"})
    void aRefusalAtPreparationWritesNothing(String engine) {
        Mockito.doReturn(Mono.error(new FeatureDisabledException("runtime-image/" + engine)))
                .when(this.scheduler).prepare(any(), any());
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, managed(engine))))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo("runtime-image/" + engine)));
        Mockito.verifyNoInteractions(this.secrets);
        Mockito.verify(this.repository, Mockito.never()).createStream(any(), any());
        Mockito.verify(this.scheduler, Mockito.never()).create(any(), any(), any(), any());
    }

    @Test
    @DisplayName("the cluster refuses: the row is removed, the quota is not counted, the original error is returned")
    void aClusterRefusalRemovesTheRow() {
        Mockito.doReturn(Mono.error(new IllegalStateException("403 networkpolicies")))
                .when(this.scheduler).create(any(), any(), any(), any());
        Stream stream = managed("kafka");
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, stream)))
                .expectErrorMessage("403 networkpolicies").verify();
        Mockito.verify(this.repository).deleteStream(this.tenant, stream);
        Mockito.verify(this.quotas, Mockito.never()).incrementOrDecrementValueForQuota(any(), any(), any());
    }

    @ParameterizedTest(name = "{0} with 3 nodes: 501 stream.multi-node, before any write")
    @ValueSource(strings = {"kafka", "pulsar"})
    void severalNodesAreNotServed(String engine) {
        Stream stream = managed(engine);
        if (stream.getOptions() instanceof KafkaOptions k) {
            k.setNumberBrokers(3);
        } else {
            ((PulsarOptions) stream.getOptions()).setNumberBrokers(3);
        }
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, stream)))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo(StreamManager.MULTI_NODE_FEATURE)));
        Mockito.verifyNoInteractions(this.scheduler, this.secrets, this.repository);
    }

    @ParameterizedTest(name = "{0}: deleted, cluster objects included, usage of ONE node")
    @ValueSource(strings = {"kafka", "pulsar"})
    void aManagedStreamIsDeleted(String engine) {
        Stream stream = managed(engine);
        stream.setId("st-1");
        stream.setCreated(Instant.parse("2026-10-19T06:00:00Z"));
        Mockito.when(this.repository.findStreamById(this.tenant, "st-1")).thenReturn(Mono.just(stream));
        AtomicReference<graal.systems.core.Usage> usage = new AtomicReference<>();
        Mockito.doAnswer(inv -> {
            usage.set(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        }).when(this.usages).createUsage(any(), any());
        StepVerifier.create(asUser(this.manager.deleteStreamById(this.tenant, "st-1"))).expectNext(stream).verifyComplete();
        Mockito.verify(this.scheduler).delete(this.tenant, stream);
        Mockito.verify(this.quotas).incrementOrDecrementValueForQuota(this.tenant, Quotas.STREAMS_MAX, -1);
        assertThat(usage.get().getProductReference()).isEqualTo("Standard_General_G4_v1");
        assertThat(usage.get().getDimensions()).containsEntry("instances", "1");
    }

    @Test
    @DisplayName("read: state and bootstrap address given by the scheduler (ClusterIP Service), plus the Ingress URL")
    @SuppressWarnings("unchecked")
    void readingAManagedStreamGivesItsAddress() {
        Stream stream = managed("kafka");
        stream.setId("st-1");
        Mockito.when(this.repository.findStreamById(this.tenant, "st-1")).thenReturn(Mono.just(stream));
        Mockito.when(this.scheduler.findStatus(this.tenant, stream)).thenReturn(Mono.just("starting"));
        Mockito.when(this.scheduler.relayAddress(this.tenant, stream)).thenReturn(Mono.just("st-abc.graal-run.svc:9092"));
        StepVerifier.create(asUser(this.manager.findStreamById(this.tenant, "st-1")))
                .assertNext(s -> {
                    assertThat(s.getStatus()).isEqualTo("starting");
                    assertThat(s.getPublicUrl()).isEqualTo("st-abc.graal-run.svc:9092");
                })
                .verifyComplete();
        Mockito.verifyNoInteractions(this.urls);
    }

    @Test
    @DisplayName("read, cluster not responding or state absent: `unknown`, the stream remains readable (before: 500 UNKNOWN, or 404)")
    void anUnreadableStatusIsUnknown() {
        Stream stream = managed("kafka");
        stream.setId("st-1");
        Mockito.when(this.repository.findStreamById(this.tenant, "st-1")).thenReturn(Mono.just(stream));
        Mockito.when(this.scheduler.relayAddress(this.tenant, stream)).thenReturn(Mono.just("st-abc.graal-run.svc:9092"));
        Mockito.when(this.scheduler.findStatus(this.tenant, stream)).thenReturn(Mono.error(
                new io.fabric8.kubernetes.client.KubernetesClientException("The timeout period of 2000ms has been exceeded")));
        StepVerifier.create(asUser(this.manager.findStreamById(this.tenant, "st-1")))
                .assertNext(s -> {
                    assertThat(s.getStatus()).isEqualTo(StreamManager.UNKNOWN);
                    assertThat(s.getPublicUrl()).isEqualTo("st-abc.graal-run.svc:9092");
                })
                .verifyComplete();
        Mockito.when(this.scheduler.findStatus(this.tenant, stream)).thenReturn(Mono.empty());
        StepVerifier.create(asUser(this.manager.findStreamById(this.tenant, "st-1")))
                .assertNext(s -> assertThat(s.getStatus()).isEqualTo(StreamManager.UNKNOWN))
                .verifyComplete();
    }

    private static Stream external() {
        Stream stream = new Stream();
        stream.setName("upstream");
        stream.setType(StreamManager.EXTERNAL);
        stream.setIdentityId("idn-claire");
        return stream;
    }

    @ParameterizedTest(name = "{0} without identity_id: 400 MISSING_PARAMETER, nothing is written (before: 500 at insertion)")
    @ValueSource(strings = {"managed", "external"})
    void aStreamWithoutIdentityIsRefused(String type) {
        Stream stream = "managed".equals(type) ? managed("kafka") : external();
        stream.setIdentityId(null);
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, stream)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("MISSING_PARAMETER"));
        Mockito.verifyNoInteractions(this.scheduler, this.secrets, this.repository);
    }

    @Test
    @DisplayName("external stream WITHOUT a password: created without a secret (before: NPE, 500)")
    void anExternalStreamWithoutPassword() {
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, external())))
                .assertNext(s -> {
                    assertThat(s.getPassword()).isNull();
                    assertThat(s.getVersion()).isEqualTo(StreamManager.UNKNOWN);
                })
                .verifyComplete();
        Mockito.verifyNoInteractions(this.secrets, this.scheduler);
    }

    @Test
    @DisplayName("external stream WITH a password: sealed in the vault, the row only keeps the secret's id")
    void anExternalStreamWithPassword() {
        Stream stream = external();
        stream.setPassword("password-upstream");
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, stream)))
                .assertNext(s -> assertThat(s.getPassword()).isEqualTo("secret-1"))
                .verifyComplete();
        Mockito.verify(this.secrets).createSecret(eq(this.tenant), any());
    }

    @Test
    @DisplayName("PATCH of an external stream (without options): passes; changing managed/external: 400 STREAM_INVALID")
    @SuppressWarnings("unchecked")
    void patchingAnExternalStream() {
        Stream old = external();
        old.setId("st-2");
        Stream renamed = external();
        renamed.setId("st-2");
        renamed.setName("upstream-v2");
        Mockito.when(this.repository.updateStream(this.tenant, renamed)).thenReturn(Mono.just(renamed));
        Mockito.when(this.search.update(any(Tenant.class), any())).thenReturn(Mono.empty());
        StepVerifier.create(asUser(this.manager.updateStream(this.tenant, old, renamed))).expectNext(renamed).verifyComplete();

        Stream managed = managed("kafka");
        managed.setId("st-2");
        StepVerifier.create(asUser(this.manager.updateStream(this.tenant, old, managed)))
                .verifyErrorSatisfies(e -> assertThat(e).hasMessageContaining("STREAM_INVALID"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("identity of a stream: without /identity/use, 400 IDENTITY_NOT_USABLE and nothing is written; with it, the stream is created")
    void theStreamIdentityMustBeUsable() {
        Stream refused = managed("kafka");
        refused.setIdentityId("idn-other");
        Mockito.when(this.rbac.hasPermission(any(), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class))).thenReturn(Mono.just(false));
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, refused)))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("IDENTITY_NOT_USABLE"))
                .verify();
        Mockito.verify(this.repository, Mockito.never()).createStream(any(), any());
        Mockito.verify(this.scheduler, Mockito.never()).create(any(), any(), any(), any());

        Stream granted = managed("kafka");
        granted.setIdentityId("idn-claire");
        Mockito.when(this.rbac.hasPermission(any(), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class))).thenReturn(Mono.just(true));
        StepVerifier.create(asUser(this.manager.createStream(this.tenant, granted))).expectNextCount(1).verifyComplete();
        Mockito.verify(this.repository).createStream(this.tenant, granted);
    }

    @Test
    @DisplayName("a reader only dials what the rule allows, the brokers a cluster announces included; a managed Kafka, its own Service")
    void whereAReaderMayGo() throws Exception {
        AtomicReference<StreamInspectorAdapter.Endpoint> endpoint = new AtomicReference<>();
        this.manager.setStreamInspectors(List.of(new StreamInspectorAdapter() {
            @Override
            public boolean supports(String engine) {
                return true;
            }

            @Override
            public Mono<StreamInspection> inspect(Endpoint asked, String topic, int limit) {
                endpoint.set(asked);
                return Mono.just(new StreamInspection());
            }
        }));
        Stream external = external();
        external.setId("st-1");
        ExternalKafkaOptions options = new ExternalKafkaOptions();
        options.setBootstrapServers(List.of("203.0.113.7:9092"));
        external.setOptions(options);
        Mockito.when(this.repository.findStreamById(this.tenant, "st-1")).thenReturn(Mono.just(external));

        StepVerifier.create(asUser(this.manager.inspectStream(this.tenant, "st-1", Mono.empty()))).expectNextCount(1).verifyComplete();
        assertThat(endpoint.get().resolver().resolve("203.0.113.8")).containsExactly(InetAddress.getByName("203.0.113.8"));
        for (String internal : List.of("127.0.0.1", "localhost", "10.0.0.7", "169.254.169.254", "st-other.graal-run.svc", "::1")) {
            assertThatThrownBy(() -> endpoint.get().resolver().resolve(internal)).as(internal).isInstanceOf(UnknownHostException.class);
        }
        // Opened by the operator, for the announced brokers as for the declared ones.
        this.manager.setAllowedCidrs("10.0.0.0/24");
        StepVerifier.create(asUser(this.manager.inspectStream(this.tenant, "st-1", Mono.empty()))).expectNextCount(1).verifyComplete();
        assertThat(endpoint.get().resolver().resolve("10.0.0.7")).containsExactly(InetAddress.getByName("10.0.0.7"));

        Stream managed = managed("kafka");
        managed.setId("st-2");
        Mockito.when(this.repository.findStreamById(this.tenant, "st-2")).thenReturn(Mono.just(managed));
        Mockito.when(this.scheduler.findStatus(this.tenant, managed)).thenReturn(Mono.just("running"));
        // An address, so that nothing is asked of a DNS server.
        Mockito.when(this.scheduler.relayAddress(this.tenant, managed)).thenReturn(Mono.just("10.43.0.9:9092"));
        StepVerifier.create(asUser(this.manager.inspectStream(this.tenant, "st-2", Mono.empty()))).expectNextCount(1).verifyComplete();
        assertThat(endpoint.get().resolver().resolve("10.43.0.9")).containsExactly(InetAddress.getByName("10.43.0.9"));
        for (String other : List.of("10.43.0.10", "203.0.113.8", "127.0.0.1")) {
            assertThatThrownBy(() -> endpoint.get().resolver().resolve(other)).as(other).isInstanceOf(UnknownHostException.class);
        }
    }
}
