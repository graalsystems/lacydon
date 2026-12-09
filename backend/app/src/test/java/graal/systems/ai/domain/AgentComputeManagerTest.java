package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentDenialTrail;
import graal.systems.ai.AgentPolicy;
import graal.systems.ai.AiException;
import graal.systems.ai.ComputeLimits;
import graal.systems.ai.RunLaunch;
import graal.systems.ai.RunLaunchVerdict;
import graal.systems.ai.adapter.AgentComputeAdapter;
import graal.systems.ai.adapter.AgentComputeAdapter.RecentRun;
import graal.systems.ai.adapter.AgentRepositoryAdapter;
import graal.systems.security.audit.AuditTrail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Les garde-fous de calcul d'une politique d'agent, jugés au lancement d'un run : chaque borne, son code stable, son
 * message qui la nomme, le refus noté dans le fil des appels et dans le journal d'audit, et le comportement d'avant
 * quand rien n'est posé.
 */
class AgentComputeManagerTest {

    static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
    /** 0,01 par minute et par instance. */
    static final Map<String, BigDecimal> PRICES = Map.of("small", new BigDecimal("0.01"), "gpu", new BigDecimal("0.50"));

    final AgentRepositoryAdapter repository = mock(AgentRepositoryAdapter.class);
    final AgentComputeAdapter compute = mock(AgentComputeAdapter.class);
    final AtomicInteger locks = new AtomicInteger();
    final AgentComputeManager manager = new AgentComputeManager(this.repository, this.compute);

    AgentComputeManagerTest() {
        this.manager.clock(Clock.fixed(NOW, ZoneOffset.UTC));
        when(this.compute.prices("t")).thenReturn(Mono.just(new AgentComputeAdapter.Prices(PRICES, "EUR")));
        when(this.compute.serializeLaunches("t")).thenReturn(Mono.fromRunnable(this.locks::incrementAndGet));
        when(this.compute.recentRuns(org.mockito.ArgumentMatchers.eq("t"), org.mockito.ArgumentMatchers.eq("agent"), org.mockito.ArgumentMatchers.any()))
                .thenReturn(Flux.empty());
    }

    void policy(ComputeLimits limits) {
        AgentPolicy policy = new AgentPolicy("p", "t", "agent", "agent", null, null, null, null, null, null, null, null, null, "u", NOW, NOW, limits);
        when(this.repository.findPolicyByPrincipal("t", "agent")).thenReturn(Mono.just(policy));
    }

    static ComputeLimits limits(List<String> instances, List<String> jobs, Long duration, Integer concurrent, String run, String day) {
        return new ComputeLimits(instances, jobs, duration, concurrent, run == null ? null : new BigDecimal(run), day == null ? null : new BigDecimal(day));
    }

    static RunLaunch launch(String type, Map<String, Integer> instances, boolean continuous, Long timeout) {
        return new RunLaunch("t", "agent", "job", "project", type, instances, continuous, timeout);
    }

    static RunLaunch launch() {
        return launch("bash", Map.of("small", 1), false, 3600L);
    }

    /** Le refus, avec ce que le filtre des agents et le journal d'audit en apprennent. */
    record Refusal(AiException error, AgentDenialTrail.Denial denial, boolean audited) {
    }

    Refusal refused(RunLaunch launch) {
        AgentDenialTrail trail = new AgentDenialTrail();
        AuditTrail audit = new AuditTrail();
        Throwable error = this.manager.authorize(launch)
                .contextWrite(c -> c.put(AgentDenialTrail.KEY, trail).put(AuditTrail.KEY, audit))
                .map(v -> (Throwable) null).onErrorResume(Mono::just).block();
        assertThat(error).as("le lancement devait être refusé").isInstanceOf(AiException.class);
        return new Refusal((AiException) error, trail.denial(), audit.denial() != null);
    }

    RunLaunchVerdict allowed(RunLaunch launch) {
        return this.manager.authorize(launch).block();
    }

    @Test
    @DisplayName("sans politique, ou sans garde-fous de calcul : le lancement passe comme avant, rien n'est compté")
    void withoutLimitsNothingChanges() {
        when(this.repository.findPolicyByPrincipal("t", "agent")).thenReturn(Mono.empty());
        assertThat(allowed(launch("ray", Map.of("gpu", 8), false, 999_999L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        policy(null);
        assertThat(allowed(launch("ray", Map.of("gpu", 8), false, 999_999L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        assertThat(this.locks.get()).isZero();
    }

    @Test
    @DisplayName("type d'instance hors liste : 403 AGENT_INSTANCE_TYPE_NOT_ALLOWED, qui nomme le type ; refus noté au fil et à l'audit")
    void instanceTypeNotAllowed() {
        policy(limits(List.of("small", "Standard_*"), null, null, null, null, null));
        assertThat(allowed(launch("bash", Map.of("small", 1), false, 60L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        assertThat(allowed(launch("bash", Map.of("Standard_G3", 1), false, 60L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);

        Refusal refusal = refused(launch("spark", Map.of("small", 1, "gpu", 4), false, 60L));
        assertThat(refusal.error().status()).isEqualTo(403);
        assertThat(refusal.error().code()).isEqualTo("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
        assertThat(refusal.error().getMessage()).contains("instance type gpu").contains("[small, Standard_*]");
        assertThat(refusal.denial()).isNotNull();
        assertThat(refusal.denial().code()).isEqualTo("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
        assertThat(refusal.audited()).isTrue();
    }

    @Test
    @DisplayName("liste vide : aucun type d'instance n'est permis")
    void emptyListAllowsNothing() {
        policy(limits(List.of(), null, null, null, null, null));
        assertThat(refused(launch()).error().code()).isEqualTo("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
    }

    @Test
    @DisplayName("type de job hors liste : 403 AGENT_JOB_TYPE_NOT_ALLOWED")
    void jobTypeNotAllowed() {
        policy(limits(null, List.of("bash", "python"), null, null, null, null));
        assertThat(allowed(launch("python", Map.of("small", 1), false, 60L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        Refusal refusal = refused(launch("ray", Map.of("small", 1), false, 60L));
        assertThat(refusal.error().code()).isEqualTo("AGENT_JOB_TYPE_NOT_ALLOWED");
        assertThat(refusal.error().getMessage()).contains("job type ray");
    }

    @Test
    @DisplayName("durée maximale posée : un job de 3600 s est coupé à 600 s, un job de 300 s garde la sienne, un job sans échéance reçoit la borne")
    void durationIsLoweredNotRefused() {
        policy(limits(null, null, 600L, null, null, null));
        assertThat(allowed(launch("bash", Map.of("small", 1), false, 3600L)).timeoutSeconds()).isEqualTo(600L);
        assertThat(allowed(launch("bash", Map.of("small", 1), false, 300L)).timeoutSeconds()).isNull();
        assertThat(allowed(launch("bash", Map.of("small", 1), false, null)).timeoutSeconds()).isEqualTo(600L);
    }

    @Test
    @DisplayName("un job continu n'a pas d'échéance à couper : 403 AGENT_RUN_DURATION_UNENFORCEABLE")
    void continuousJobCannotBeCapped() {
        policy(limits(null, null, 600L, null, null, null));
        Refusal refusal = refused(launch("bash", Map.of("small", 1), true, 3600L));
        assertThat(refusal.error().code()).isEqualTo("AGENT_RUN_DURATION_UNENFORCEABLE");
        assertThat(refusal.error().getMessage()).contains("600 s");
    }

    @Test
    @DisplayName("plafond de dépense par run : prix × échéance ; au-dessus 403 AGENT_RUN_COST_EXCEEDED, au plafond ou dessous passe")
    void runCostCap() {
        // 1 instance « small » à 0,01/min, 60 min = 0,60 ; 4 « small » = 2,40.
        policy(limits(null, null, null, null, "1.00", null));
        assertThat(allowed(launch("bash", Map.of("small", 1), false, 3600L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        Refusal refusal = refused(launch("spark", Map.of("small", 4), false, 3600L));
        assertThat(refusal.error().status()).isEqualTo(403);
        assertThat(refusal.error().code()).isEqualTo("AGENT_RUN_COST_EXCEEDED");
        assertThat(refusal.error().getMessage()).contains("1.00 EUR").contains("2.4 EUR").contains("3600 s");
        // La borne de durée raccourcit l'échéance : le même run, borné à 10 minutes, coûte 0,40 et passe.
        policy(limits(null, null, 600L, null, "1.00", null));
        assertThat(allowed(launch("spark", Map.of("small", 4), false, 3600L)).timeoutSeconds()).isEqualTo(600L);
    }

    @Test
    @DisplayName("la grille publiée (GET /instance-types, price_per_minute) est celle de l'estimation : prix × pods × minutes au plafond passe, un centime de moins refuse")
    void thePublishedPriceIsTheOneTheGuardEstimatesWith() {
        // Issue tranibor-agents#104 : l'agent calcule son pire cas sur prices(), le garde-fou juge sur les mêmes chiffres.
        AgentComputeAdapter.Prices published = this.manager.prices("t").block();
        assertThat(published).isNotNull();
        assertThat(published.currency()).isEqualTo("EUR");
        assertThat(published.perInstanceMinute()).isEqualTo(PRICES);
        BigDecimal worstCase = published.perInstanceMinute().get("small").multiply(BigDecimal.valueOf(4)).multiply(BigDecimal.valueOf(60));
        policy(limits(null, null, null, null, worstCase.toPlainString(), null));
        assertThat(allowed(launch("spark", Map.of("small", 4), false, 3600L))).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        policy(limits(null, null, null, null, worstCase.subtract(new BigDecimal("0.01")).toPlainString(), null));
        assertThat(refused(launch("spark", Map.of("small", 4), false, 3600L)).error().code()).isEqualTo("AGENT_RUN_COST_EXCEEDED");
        // Un type sans prix publié est celui que le garde-fou refuse en AGENT_RUN_COST_UNKNOWN.
        assertThat(published.perInstanceMinute()).doesNotContainKey("mystery");
        assertThat(refused(launch("bash", Map.of("mystery", 1), false, 60L)).error().code()).isEqualTo("AGENT_RUN_COST_UNKNOWN");
    }

    @Test
    @DisplayName("un plafond de dépense ne s'ouvre jamais sur l'inconnu : sans échéance 403 AGENT_RUN_COST_UNBOUNDED, sans prix 403 AGENT_RUN_COST_UNKNOWN")
    void costCapFailsClosed() {
        policy(limits(null, null, null, null, "1000", null));
        assertThat(refused(launch("bash", Map.of("small", 1), true, null)).error().code()).isEqualTo("AGENT_RUN_COST_UNBOUNDED");
        assertThat(refused(launch("bash", Map.of("small", 1), false, null)).error().code()).isEqualTo("AGENT_RUN_COST_UNBOUNDED");
        Refusal unpriced = refused(launch("bash", Map.of("mystery", 1), false, 60L));
        assertThat(unpriced.error().code()).isEqualTo("AGENT_RUN_COST_UNKNOWN");
        assertThat(unpriced.error().getMessage()).contains("[mystery]");
    }

    @Test
    @DisplayName("runs simultanés : au plafond, 429 AGENT_CONCURRENT_RUNS_EXCEEDED avec Retry-After ; les runs finis ne comptent pas ; les lancements sont sérialisés")
    void concurrentRuns() {
        policy(limits(null, null, null, 2, null, null));
        when(this.compute.recentRuns("t", "agent", NOW.minusSeconds(86_400))).thenReturn(Flux.just(
                run("r1", true, false, 3600L, NOW.minusSeconds(600), NOW.minusSeconds(500)),
                run("r2", false, true, 3600L, NOW.minusSeconds(9000), NOW.minusSeconds(100))));
        assertThat(allowed(launch())).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        assertThat(this.locks.get()).isEqualTo(1);

        when(this.compute.recentRuns("t", "agent", NOW.minusSeconds(86_400))).thenReturn(Flux.just(
                run("r1", true, false, 3600L, NOW.minusSeconds(600), NOW.minusSeconds(500)),
                run("r2", true, false, 3600L, NOW.minusSeconds(300), NOW.minusSeconds(100)),
                run("r3", false, true, 3600L, NOW.minusSeconds(9000), NOW.minusSeconds(100))));
        Refusal refusal = refused(launch());
        assertThat(refusal.error().status()).isEqualTo(429);
        assertThat(refusal.error().retryAfterSeconds()).isEqualTo(60L);
        assertThat(refusal.error().code()).isEqualTo("AGENT_CONCURRENT_RUNS_EXCEEDED");
        assertThat(refusal.error().getMessage()).contains("2 run(s) in progress").contains("2 at a time");
    }

    @Test
    @DisplayName("dépense du jour : runs finis à leur durée facturée, runs en cours à leur échéance, plus le nouveau run ; au-dessus 429 AGENT_DAILY_COST_EXCEEDED")
    void dailyCost() {
        // Un run fini : démarré 20 min avant sa fin = 0,20. Un run en cours, échéance 1 h = 0,60. Le nouveau, 1 h = 0,60. Total 1,40.
        when(this.compute.recentRuns("t", "agent", NOW.minusSeconds(86_400))).thenReturn(Flux.just(
                new RecentRun("done", NOW.minusSeconds(7200), NOW.minusSeconds(6000), NOW.minusSeconds(4800), false, true, Map.of("small", 1), 3600L),
                run("live", true, false, 3600L, NOW.minusSeconds(600), NOW.minusSeconds(500))));
        policy(limits(null, null, null, null, null, "1.40"));
        assertThat(allowed(launch())).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
        policy(limits(null, null, null, null, null, "1.39"));
        Refusal refusal = refused(launch());
        assertThat(refusal.error().status()).isEqualTo(429);
        assertThat(refusal.error().code()).isEqualTo("AGENT_DAILY_COST_EXCEEDED");
        assertThat(refusal.error().retryAfterSeconds()).isEqualTo(3600L);
        assertThat(refusal.error().getMessage()).contains("1.39 EUR per 24 hours").contains("0.8 already estimated");
    }

    @Test
    @DisplayName("une politique révoquée n'est plus jugée ici (le filtre la refuse déjà : AGENT_REVOKED)")
    void revokedPolicyIsLeftToTheFilter() {
        AgentPolicy revoked = new AgentPolicy("p", "t", "agent", "agent", null, null, null, null, null, null, NOW, "u", "x", "u", NOW, NOW,
                limits(List.of(), null, null, null, null, null));
        when(this.repository.findPolicyByPrincipal("t", "agent")).thenReturn(Mono.just(revoked));
        assertThat(allowed(launch())).isEqualTo(RunLaunchVerdict.UNRESTRICTED);
    }

    static RecentRun run(String id, boolean occupying, boolean finished, Long timeout, Instant started, Instant updated) {
        return new RecentRun(id, started, started, updated, occupying, finished, Map.of("small", 1), timeout);
    }
}
