package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.EndpointKeys;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.extension.SealedValueOwner;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.Endpoint;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.EndpointSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.vault.RoutingTenantSecretStore;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.ConnectException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR 0063: what a pass says of the endpoints whose cluster does not answer, and how long it takes to say it. */
class ServingKeysRotationUnreachableTest {

    /** Endpoints asked to the scheduler. */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    private final DatabaseClient database = mock(DatabaseClient.class);

    /** Every query of the endpoints answers {@code rows}; every other table is empty. */
    @SuppressWarnings("unchecked")
    private void endpoints(List<ServingKeysRotation.Candidate> rows) {
        when(this.database.sql(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
            RowsFetchSpec<Object> fetch = mock(RowsFetchSpec.class);
            when(spec.map(any(BiFunction.class))).thenReturn(fetch);
            when(fetch.all()).thenReturn(sql.contains("s_system.endpoint") ? Flux.fromIterable(rows) : Flux.empty());
            return spec;
        });
    }

    private ServingKeysRotation rotation(Function<String, Mono<Boolean>> cluster) {
        TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
        when(tenants.findTenantById(anyString())).thenAnswer(call -> {
            Tenant tenant = new Tenant();
            tenant.setId(call.getArgument(0));
            return Mono.just(tenant);
        });
        EndpointRepositoryAdapter repository = mock(EndpointRepositoryAdapter.class);
        when(repository.findEndpointById(any(), anyString())).thenAnswer(call -> {
            Endpoint endpoint = new Endpoint();
            endpoint.setId(call.getArgument(1));
            return Mono.just(endpoint);
        });
        EndpointSchedulerAdapter scheduler = mock(EndpointSchedulerAdapter.class);
        when(scheduler.dependsOnPreviousRoot(any(), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(call -> {
            String id = ((Endpoint) call.getArgument(1)).getId();
            return Mono.defer(() -> {
                this.asked.add(id);
                return cluster.apply(id);
            });
        });
        return new ServingKeysRotation(this.database, tenants, repository, scheduler,
                new EndpointKeys("current-root-0123456789", List.of("previous-root-0123456789")), "");
    }

    private static List<ServingKeysRotation.Candidate> on(String infrastructure, int count) {
        List<ServingKeysRotation.Candidate> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new ServingKeysRotation.Candidate("t", infrastructure + "-" + i, infrastructure));
        }
        return rows;
    }

    @Test
    @DisplayName("40 endpoints on a silent infrastructure are named after one time limit, the 3 of another one are not")
    void silentInfrastructureIsAskedOnce() {
        List<ServingKeysRotation.Candidate> rows = on("silent", 40);
        rows.addAll(on("up", 3));
        endpoints(rows);
        ServingKeysRotation rotation = rotation(id -> id.startsWith("silent") ? Mono.never() : Mono.just(false));

        for (int pass = 1; pass <= 2; pass++) {
            this.asked.clear();
            StepVerifier.withVirtualTime(() -> rotation.pass(false))
                    .thenAwait(Duration.ofSeconds(15))
                    .assertNext(named -> assertThat(named).extracting(ServingKeysRotation.Dependent::endpointId).hasSize(40)
                            .allMatch(id -> id.startsWith("silent")))
                    .expectComplete()
                    .verify(Duration.ofSeconds(5));
            // Eight at a time: the first eight wait, the others are not asked. The next pass asks again.
            assertThat(this.asked).as("pass %s", pass).filteredOn(id -> id.startsWith("silent")).hasSize(8);
            assertThat(this.asked).filteredOn(id -> id.startsWith("up")).hasSize(3);
        }
    }

    @Test
    @DisplayName("a cluster that cannot be reached is asked once per pass; a refusal about one object is not held against it")
    void unreachableButNotRefused() {
        List<ServingKeysRotation.Candidate> rows = on("down", 20);
        rows.addAll(on("strict", 20));
        endpoints(rows);
        ServingKeysRotation rotation = rotation(id -> Mono.error(id.startsWith("down")
                ? new KubernetesClientException("An error has occurred.", new ConnectException("Connection refused"))
                : new KubernetesClientException("forbidden", 403, null)));

        List<ServingKeysRotation.Dependent> named = rotation.pass(false).block(Duration.ofSeconds(5));

        assertThat(named).hasSize(40);
        assertThat(this.asked).filteredOn(id -> id.startsWith("down")).hasSizeLessThanOrEqualTo(8);
        assertThat(this.asked).filteredOn(id -> id.startsWith("strict")).hasSize(20);
    }

    @Test
    @DisplayName("what the Kubernetes client throws for a closed port is read as an infrastructure that cannot be reached")
    void closedPort() throws java.io.IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        endpoints(on("closed", 20));
        Config config = new ConfigBuilder(Config.empty()).withMasterUrl("http://127.0.0.1:" + port)
                .withRequestRetryBackoffLimit(0).build();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build()) {
            ServingKeysRotation rotation = rotation(id -> Mono.fromCallable(() -> client.pods().inNamespace("n").list().getItems().isEmpty())
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()));

            assertThat(rotation.pass(false).block(Duration.ofSeconds(30))).hasSize(20);
        }
        assertThat(this.asked).hasSizeLessThanOrEqualTo(8);
    }

    @Test
    @DisplayName("an endpoint whose cluster fails is named and the rotation is not complete")
    void uncheckedEndpointKeepsTheRotationIncomplete() {
        endpoints(on("broken", 1));

        TenantSecretsRotation.Report report = report(rotation(id -> Mono.error(new IllegalStateException("no answer"))));

        assertThat(report.endpointsOnPreviousKey()).containsExactly(new ServingKeysRotation.Dependent("t", "broken-0"));
        assertThat(report.complete()).isFalse();
        assertThat(report(rotation(id -> Mono.just(false))).complete()).as("once it can be checked").isTrue();
    }

    private TenantSecretsRotation.Report report(ServingKeysRotation serving) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("store", new RoutingTenantSecretStore(
                new EncryptedMetadataTenantSecretStore("current-root-0123456789", List.of("previous-root-0123456789"))));
        beans.registerSingleton("serving", serving);
        return new TenantSecretsRotation(this.database, beans.getBeanProvider(TenantSecretStore.class),
                beans.getBeanProvider(LeaderElection.class), beans.getBeanProvider(SealedValueOwner.class),
                beans.getBeanProvider(ServingKeysRotation.class), false).status().block(Duration.ofSeconds(5));
    }
}
