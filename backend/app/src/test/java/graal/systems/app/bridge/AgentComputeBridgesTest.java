package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.RunLaunch;
import graal.systems.ai.RunLaunchVerdict;
import graal.systems.ai.adapter.AgentRepositoryAdapter;
import graal.systems.ai.domain.AgentComputeManager;
import graal.systems.ai.port.AgentComputeInputPort;
import graal.systems.billing.Price;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.TooManyRequestsException;
import graal.systems.system.BashOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RayOptions;
import graal.systems.system.SparkOptions;
import graal.systems.system.adapter.InstanceTypePriceAdapter;
import graal.systems.system.adapter.RunLaunchGuardAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.javamoney.moneta.Money;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The bridge of the compute guardrails: only machine tokens are assessed, with what the run really requests
 * (type chosen at launch included); the refusal from {@code ai} becomes an explicit 403/429 of the API;
 * governance disabled = as before.
 */
class AgentComputeBridgesTest {

    @SuppressWarnings("unchecked")
    final ObjectProvider<AgentComputeInputPort> provider = mock(ObjectProvider.class);
    final AgentComputeInputPort port = mock(AgentComputeInputPort.class);
    final RunLaunchGuardAdapter bridge;
    final Tenant tenant = new Tenant();

    @SuppressWarnings("unchecked")
    AgentComputeBridgesTest() {
        when(this.provider.getIfAvailable()).thenReturn(this.port);
        this.bridge = new AgentComputeBridges(this.provider, mock(ObjectProvider.class), mock(ObjectProvider.class)).agentRunLaunchGuardBridge();
        this.tenant.setId("t");
    }

    static InternalAuthentication caller(AuthenticationType type, String azp) {
        Jwt jwt = Jwt.withTokenValue("x").header("alg", "none").claim("azp", azp).subject(azp).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        return new InternalAuthentication("t", type, null, jwt, null, false, null);
    }

    static Job job() {
        Job job = new Job();
        job.setId("job");
        job.setProjectId("project");
        job.setTimeoutSeconds(1800L);
        BashOptions options = new BashOptions();
        options.setInstanceType("small");
        job.setOptions(options);
        return job;
    }

    Mono<Long> check(InternalAuthentication caller, Job job, JobRun run) {
        return this.bridge.check(this.tenant, job, run).contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller));
    }

    @Test
    @DisplayName("a machine token is judged with the real job: principal, project, job type, instance types, deadline")
    void aMachineTokenIsJudgedWithTheRealRun() {
        when(this.port.authorize(any())).thenReturn(Mono.just(new RunLaunchVerdict(600L)));
        StepVerifier.create(check(caller(AuthenticationType.CLIENT, "agent-1"), job(), new JobRun())).expectNext(600L).verifyComplete();
        ArgumentCaptor<RunLaunch> launch = ArgumentCaptor.forClass(RunLaunch.class);
        verify(this.port).authorize(launch.capture());
        assertThat(launch.getValue().principalId()).isEqualTo("agent-1");
        assertThat(launch.getValue().projectId()).isEqualTo("project");
        assertThat(launch.getValue().jobType()).isEqualTo("bash");
        assertThat(launch.getValue().instanceTypes()).containsEntry("small", 1);
        assertThat(launch.getValue().timeoutSeconds()).isEqualTo(1800L);
        assertThat(launch.getValue().continuous()).isFalse();
    }

    @Test
    @DisplayName("the instance type chosen at launch and the pods of a distributed Spark are judged, not only that of the stored job")
    void everyPodIsJudged() {
        Job spark = job();
        SparkOptions options = new SparkOptions();
        options.setInstanceType("small");
        options.setExecutorInstanceType("gpu");
        options.setNumberExecutors(3);
        spark.setOptions(options);
        assertThat(AgentComputeBridges.instanceTypesOf(spark)).containsEntry("small", 1).containsEntry("gpu", 3);
    }

    @Test
    @DisplayName("a distributed Ray is judged on ALL its pods (head + workers, at the workers' size): price x number of pods; in local mode, a single one")
    void aDistributedRayIsJudgedOnEveryPod() {
        Job ray = job();
        RayOptions options = new RayOptions();
        options.setInstanceType("small");
        options.setWorkerInstanceType("big");
        options.setNumberWorkers(3);
        ray.setOptions(options);
        assertThat(AgentComputeBridges.instanceTypesOf(ray)).containsOnly(java.util.Map.entry("big", 4));
        options.setNumberWorkers(1);
        assertThat(AgentComputeBridges.instanceTypesOf(ray)).containsOnly(java.util.Map.entry("small", 1));
    }

    @Test
    @DisplayName("a user, or a request without authentication, are not judged: as before")
    void othersAreNotJudged() {
        StepVerifier.create(check(caller(AuthenticationType.USER, "alice"), job(), new JobRun())).verifyComplete();
        StepVerifier.create(this.bridge.check(this.tenant, job(), new JobRun())).verifyComplete();
        verify(this.port, never()).authorize(any());
    }

    @Test
    @DisplayName("403 from ai → ForbiddenException (403), 429 → TooManyRequestsException with its Retry-After, code and message kept")
    void refusalsKeepTheirCodeAndStatus() {
        when(this.port.authorize(any())).thenReturn(Mono.error(AiException.forbidden("AGENT_RUN_COST_EXCEEDED", "caps a run at 1 EUR")));
        StepVerifier.create(check(caller(AuthenticationType.CLIENT, "agent-1"), job(), new JobRun()))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(ForbiddenException.class).hasMessageContaining("AGENT_RUN_COST_EXCEEDED").hasMessageContaining("caps a run at 1 EUR");
                });
        when(this.port.authorize(any())).thenReturn(Mono.error(AiException.tooManyRequests("AGENT_CONCURRENT_RUNS_EXCEEDED", "2 at a time", 60)));
        StepVerifier.create(check(caller(AuthenticationType.CLIENT, "agent-1"), job(), new JobRun()))
                .verifyErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(TooManyRequestsException.class).hasMessageContaining("AGENT_CONCURRENT_RUNS_EXCEEDED");
                    assertThat(((TooManyRequestsException) e).getRetryAfterSeconds()).isEqualTo(60);
                });
    }

    @Test
    @DisplayName("governance disabled by its flag: the launch goes through as before")
    void disabledGovernanceChangesNothing() {
        when(this.port.authorize(any())).thenReturn(Mono.error(new FeatureDisabledException("agents")));
        StepVerifier.create(check(caller(AuthenticationType.CLIENT, "agent-1"), job(), new JobRun())).verifyComplete();
    }

    static Price price(ProductType type, String reference, String monthly) {
        Price price = new Price();
        price.setProductType(type);
        price.setProductReference(reference);
        price.setAmount(Money.of(new BigDecimal(monthly), "EUR"));
        return price;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("GET /instance-types publishes the price list of the guardrail itself: monthly INSTANCE price ÷ 43,200, excluding other products, no price = absent")
    void theCataloguePriceIsTheGuardOne() {
        // The real path: system bridge -> ai port (AgentComputeManager) -> ai bridge -> billing price list. No second
        //     computation.
        PriceManagerInputPort grid = mock(PriceManagerInputPort.class);
        when(grid.findPrices(any())).thenReturn(Flux.just(price(ProductType.INSTANCE, "small", "432"),
                price(ProductType.EGRESS, "small", "999"), price(ProductType.INSTANCE, "gpu", "4320")));
        ObjectProvider<PriceManagerInputPort> prices = mock(ObjectProvider.class);
        when(prices.getObject()).thenReturn(grid);
        ObjectProvider<AgentComputeInputPort> guard = mock(ObjectProvider.class);
        AgentComputeBridges bridges = new AgentComputeBridges(guard, mock(ObjectProvider.class), prices);
        AgentComputeManager manager = new AgentComputeManager(mock(AgentRepositoryAdapter.class), bridges.agentComputeBridge());
        when(guard.getIfAvailable()).thenReturn(manager);

        InstanceTypePriceAdapter.Prices published = bridges.instanceTypePriceBridge().prices(this.tenant).block();
        assertThat(published).isNotNull();
        assertThat(published.currency()).isEqualTo("EUR");
        assertThat(published.perInstanceMinute().get("small")).isEqualByComparingTo("0.01");
        assertThat(published.perInstanceMinute().get("gpu")).isEqualByComparingTo("0.1");
        assertThat(published.perInstanceMinute()).doesNotContainKey("mystery");
        assertThat(published.perInstanceMinute()).isEqualTo(manager.prices("t").block().perInstanceMinute());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("without the ai port: no price published, the catalog is returned as before")
    void noGuardNoPrice() {
        ObjectProvider<AgentComputeInputPort> none = mock(ObjectProvider.class);
        AgentComputeBridges bridges = new AgentComputeBridges(none, mock(ObjectProvider.class), mock(ObjectProvider.class));
        StepVerifier.create(bridges.instanceTypePriceBridge().prices(this.tenant)).verifyComplete();
    }
}
