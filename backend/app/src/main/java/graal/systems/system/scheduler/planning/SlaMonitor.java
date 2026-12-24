package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.Job;
import graal.systems.system.Notification;
import graal.systems.system.Notifications;
import graal.systems.system.Sla;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter.Kind;
import graal.systems.system.adapter.SlaRepositoryAdapter.Target;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.domain.SlaRules;
import graal.systems.system.domain.notifications.AlertPayload;
import graal.systems.system.port.NotificationManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Service level monitoring (lot L5, 2026-10-21, ADR 0083 §5): every {@code interval}, the LEADER replica
 * evaluates the commitment ({@code sla}) of each job and workflow that declares one ({@link SlaRules}) and
 * notifies on {@code notifications.on_alert} — mail, webhook, Event Hub or Teams.
 *
 * <p><b>De-duplication.</b> An open alert lives in {@code s_system.sla_alert}, one row per
 * (tenant, target, type): it is notified only when it is OPENED (insert won, so only once
 * even with two replicas), then stays quiet as long as the condition holds. When the condition ceases, the row
 * is closed and an {@code sla.recovered} event is sent — the recovery.</p>
 *
 * <p>{@code graal.system.sla.interval} (1 min by default, {@code 0} turns it off);
 * {@code graal.system.sla.window-days} (30) bounds the history read for the p95.</p>
 */
@Slf4j
@Service
public class SlaMonitor implements SmartLifecycle {

    private final SlaRepositoryAdapter slas;
    private final JobRepositoryAdapter jobs;
    private final WorkflowRepositoryAdapter workflows;
    private final TenantRegistryAdapter tenants;
    private final NotificationManagerInputPort notifier;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Duration interval;
    private final int windowDays;
    private final String issuers;
    private final String console;
    private volatile Disposable loop;

    @Autowired
    public SlaMonitor(SlaRepositoryAdapter slas, JobRepositoryAdapter jobs, WorkflowRepositoryAdapter workflows,
                      TenantRegistryAdapter tenants, NotificationManagerInputPort notifier, ObjectProvider<LeaderElection> leadership,
                      InstantFactory instantFactory,
                      @Value("${graal.system.sla.interval:PT1M}") Duration interval,
                      @Value("${graal.system.sla.window-days:30}") int windowDays,
                      @Value("${keycloak.issuers:}") String issuers,
                      @Value("${public.urls.console:}") String console) {
        this(slas, jobs, workflows, tenants, notifier, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory,
                interval, windowDays, issuers, console);
    }

    SlaMonitor(SlaRepositoryAdapter slas, JobRepositoryAdapter jobs, WorkflowRepositoryAdapter workflows,
               TenantRegistryAdapter tenants, NotificationManagerInputPort notifier, LeaderElection leadership,
               InstantFactory instantFactory, Duration interval, int windowDays, String issuers, String console) {
        this.slas = slas;
        this.jobs = jobs;
        this.workflows = workflows;
        this.tenants = tenants;
        this.notifier = notifier;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.interval = interval;
        this.windowDays = windowDays;
        this.issuers = issuers;
        this.console = console;
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** A sweep at time {@code now}: the number of alerts notified (openings and recoveries). */
    Mono<Long> sweep(Instant now) {
        if (!enabled() || !this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        return this.slas.findTargetsWithSla()
                .concatMap(target -> SystemAuthentications.runAsSystem(evaluate(target, now), target.tenantId(), this.issuers)
                        .onErrorResume(e -> {
                            log.warn("service monitoring {} {} ({}): evaluation impossible: {}", target.kind(), target.id(), target.tenantId(), e.toString());
                            return Mono.just(0L);
                        }))
                .reduce(0L, Long::sum);
    }

    private Mono<Long> evaluate(Target target, Instant now) {
        return this.tenants.findTenantById(target.tenantId()).flatMap(tenant -> load(tenant, target).flatMap(subject -> {
            Instant since = now.minus(Duration.ofDays(this.windowDays));
            return Mono.zip(this.slas.window(target.tenantId(), target.kind(), target.id(), since),
                            this.slas.findOpenAlerts(target.tenantId(), target.kind(), target.id()).collectList())
                    .flatMap(t -> {
                        Map<String, String> active = SlaRules.evaluate(subject.sla(), subject.timeoutSeconds(), t.getT1(), now);
                        Set<String> open = new HashSet<>();
                        t.getT2().forEach(a -> open.add(a.type()));
                        return Flux.fromIterable(active.entrySet())
                                .filter(e -> !open.contains(e.getKey()))
                                .concatMap(e -> this.slas.openAlert(target.tenantId(), target.kind(), target.id(), e.getKey(), now)
                                        .filter(Boolean::booleanValue)
                                        .flatMap(opened -> notify(tenant, target, subject, e.getKey(), e.getValue(), now)))
                                .concatWith(Flux.fromIterable(open)
                                        .filter(type -> !active.containsKey(type))
                                        .concatMap(type -> this.slas.closeAlert(target.tenantId(), target.kind(), target.id(), type)
                                                .filter(Boolean::booleanValue)
                                                .flatMap(closed -> notify(tenant, target, subject, SlaRules.RECOVERED,
                                                        "end of alert '" + type + "'", now))))
                                .count();
                    });
        }));
    }

    private record Subject(String projectId, String name, Sla sla, Long timeoutSeconds, Notifications notifications) {
    }

    private Mono<Subject> load(Tenant tenant, Target target) {
        if (target.kind() == Kind.JOB) {
            return this.jobs.findJobByJobId(tenant, target.id())
                    .filter(j -> j.getSla() != null)
                    .map((Job j) -> new Subject(j.getProjectId(), j.getName(), j.getSla(), j.getTimeoutSeconds(), j.getNotifications()));
        }
        return this.workflows.findWorkflowById(tenant, target.id())
                .filter(w -> w.getSla() != null)
                .map((Workflow w) -> new Subject(w.getProjectId(), w.getName(), w.getSla(), null, w.getNotifications()));
    }

    private Mono<Long> notify(Tenant tenant, Target target, Subject subject, String type, String detail, Instant now) {
        List<Notification> to = subject.notifications() == null ? null : subject.notifications().getOnAlert();
        if (to == null || to.isEmpty()) {
            return Mono.just(0L);
        }
        Map<String, Object> payload = AlertPayload.sla(tenant, target.kind() == Kind.JOB ? "job" : "workflow", subject.projectId(),
                target.id(), subject.name(), type, detail, now, this.console);
        // The channels do blocking network I/O: off the event loop.
        return Mono.fromRunnable(() -> this.notifier.onAlert(to, tenant, payload))
                .subscribeOn(Schedulers.boundedElastic())
                .thenReturn(1L);
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("service monitoring: disabled (graal.system.sla.interval=0)");
            return;
        }
        log.info("service monitoring: sweep every {} (leader only), window {} d", this.interval, this.windowDays);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("service monitoring: sweep failed", e);
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
