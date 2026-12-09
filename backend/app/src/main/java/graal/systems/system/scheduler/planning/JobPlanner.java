// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.JobRun;
import graal.systems.system.LogicalDate;
import graal.systems.system.PlannedJob;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.JobScheduleRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.domain.JobPlanning;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Le planificateur cron, DANS graal-api (R2.3, ADR 0018). Il remplace le CronJob Kubernetes
 * {@code batch/v1beta1} que l'ordonnanceur créait à la création du job — une API supprimée depuis
 * Kubernetes 1.25, et un objet que le Role {@code graal-scheduler} ne permet pas.
 *
 * <p>À chaque tic ({@code graal.system.planner.interval}, 15 s par défaut) : réserver les échéances
 * dues ({@link JobScheduleRepositoryAdapter#claimDue} : {@code FOR UPDATE SKIP LOCKED}, échéance
 * avancée dans la même transaction, VALIDÉE avant tout lancement), puis lancer pour chacune les dates
 * logiques que donne sa politique de rattrapage ({@link JobPlanning#fires}) : un run NORMAL de job
 * par {@link JobManagerInputPort#createRunForJob}, ou — depuis le 2026-10-06 — un run de workflow
 * par {@link WorkflowManagerInputPort#createRunForWorkflow}. Le même chemin qu'un run lancé à la main,
 * donc les mêmes enrichisseurs, les mêmes quotas.
 *
 * <p><b>Au plus une fois, sur une seule réplique.</b> Seule la réplique LEADER tique (même élection que
 * le suivi des runs, {@link LeaderElection}) ; et une échéance n'est réservée qu'une fois même si deux
 * répliques se croyaient leader un instant (verrou de ligne, avance dans la transaction). L'avance est
 * validée AVANT la création des runs : si graal-api meurt entre les deux, ces runs-là sont perdus,
 * jamais doublés. Preuve : {@code PlannerCatchUpTwoReplicasTest}.
 *
 * <p><b>Rattrapage</b> (2026-10-06) : après un redémarrage ou un changement de leader, les occurrences
 * manquées dans la fenêtre ({@code graal.system.planner.catch-up-window}, 24 h) sont lancées selon la
 * politique de la planification ({@code catch_up} : none, last — défaut —, all), chaque run portant sa
 * date logique ({@link LogicalDate}).
 *
 * <p><b>Identité.</b> Le run est créé sous l'identité système ({@link SystemAuthentications}) : un
 * planificateur n'a pas d'utilisateur, et le droit de planifier a été vérifié quand le {@code schedule}
 * a été écrit (création ou PATCH, {@code JOB_EDIT} / {@code WORKFLOW_EDIT}).
 */
@Slf4j
@Service
public class JobPlanner implements SmartLifecycle {

    static final DateTimeFormatter RUN_NAME = DateTimeFormatter.ofPattern("'cron-'yyyyMMdd-HHmm").withZone(ZoneOffset.UTC);

    /** Un run lancé par un tic : sa cible, son identifiant et sa date logique. */
    public record Fired(String kind, String targetId, String runId, Instant logicalDate) {
    }

    private final JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final JobManagerInputPort jobManagerInputPort;
    private final WorkflowManagerInputPort workflowManagerInputPort;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final boolean enabled;
    private final Duration interval;
    private final int batch;
    private final Duration catchUpWindow;
    private final int catchUpMax;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public JobPlanner(JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                      @Lazy JobManagerInputPort jobManagerInputPort, @Lazy WorkflowManagerInputPort workflowManagerInputPort,
                      ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                      @Value("${graal.system.planner.enabled:true}") boolean enabled,
                      @Value("${graal.system.planner.interval:PT15S}") Duration interval,
                      @Value("${graal.system.planner.batch:20}") int batch,
                      @Value("${graal.system.planner.catch-up-window:PT24H}") Duration catchUpWindow,
                      @Value("${graal.system.planner.catch-up-max:24}") int catchUpMax,
                      @Value("${keycloak.issuers:}") String issuers) {
        this(jobScheduleRepositoryAdapter, tenantRegistryAdapter, jobManagerInputPort, workflowManagerInputPort,
                leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, enabled, interval, batch,
                catchUpWindow, catchUpMax, issuers);
    }

    public JobPlanner(JobScheduleRepositoryAdapter jobScheduleRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                      JobManagerInputPort jobManagerInputPort, WorkflowManagerInputPort workflowManagerInputPort,
                      LeaderElection leadership, InstantFactory instantFactory, boolean enabled, Duration interval, int batch,
                      Duration catchUpWindow, int catchUpMax, String issuers) {
        this.jobScheduleRepositoryAdapter = jobScheduleRepositoryAdapter;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.jobManagerInputPort = jobManagerInputPort;
        this.workflowManagerInputPort = workflowManagerInputPort;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.enabled = enabled;
        this.interval = interval;
        this.batch = batch;
        this.catchUpWindow = catchUpWindow;
        this.catchUpMax = catchUpMax;
        this.issuers = issuers;
    }

    /**
     * Un tic : les runs lancés pour les échéances dues à {@code now}. Une échéance en échec (locataire
     * disparu, infrastructure supprimée, quota) est journalisée et n'arrête pas les autres. Une réplique
     * qui n'est pas leader ne fait rien.
     */
    public Flux<Fired> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Flux.empty();
        }
        // collectList : la réservation est VALIDÉE (fin de la transaction) avant le premier lancement.
        return this.jobScheduleRepositoryAdapter.claimDue(now, this.batch, planned -> JobPlanning.nextFire(planned, now))
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(planned -> Flux.fromIterable(JobPlanning.fires(planned, now, this.interval.multipliedBy(2),
                                this.catchUpWindow, this.catchUpMax))
                        .concatMap(logicalDate -> fire(planned, logicalDate)
                                .doOnNext(fired -> log.info("planificateur : run {} lancé pour le {} {} (locataire {}, date logique {})",
                                        fired.runId(), planned.kind(), planned.jobId(), planned.tenantId(), logicalDate))
                                .onErrorResume(e -> {
                                    // Lot L2 (2026-10-21) : max_active_runs atteint, l'échéance est SAUTÉE (pas un incident).
                                    if (e instanceof graal.systems.core.ConflictException conflict && conflict.getError() != null
                                            && StandardErrorCodes.WORKFLOW_CONCURRENCY.getCode().equals(conflict.getError().getCode())) {
                                        log.info("planificateur : date logique {} du {} {} (locataire {}) sautée, {}",
                                                logicalDate, planned.kind(), planned.jobId(), planned.tenantId(), conflict.getError().getMessage());
                                        return Mono.empty();
                                    }
                                    log.warn("planificateur : date logique {} du {} {} (locataire {}) sans run : {}",
                                            logicalDate, planned.kind(), planned.jobId(), planned.tenantId(), e.toString());
                                    return Mono.empty();
                                })));
    }

    private Mono<Fired> fire(PlannedJob planned, Instant logicalDate) {
        Metadata metadata = new Metadata();
        LogicalDate.set(metadata, logicalDate);
        String name = RUN_NAME.format(logicalDate);
        String description = "Run planifié (cron « " + planned.cron() + " », " + planned.timezone() + ", date logique " + logicalDate + ")";
        Mono<Tenant> tenant = this.tenantRegistryAdapter.findTenantById(planned.tenantId());
        Mono<Fired> fired;
        if (planned.isWorkflow()) {
            WorkflowRun run = new WorkflowRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(planned.infrastructureId());
            run.setDeviceId(planned.deviceId());
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            fired = tenant.flatMap(t -> this.workflowManagerInputPort.createRunForWorkflow(t, planned.jobId(), run))
                    .map(r -> new Fired(PlannedJob.WORKFLOW, planned.jobId(), r.getId(), logicalDate));
        } else {
            JobRun run = new JobRun();
            run.setName(name);
            run.setDescription(description);
            run.setInfrastructureId(planned.infrastructureId());
            run.setDeviceId(planned.deviceId());
            // Le PROPRIÉTAIRE du run est l'appelant lui-même, comme createRunForJob l'exige d'un client
            // (revue sécurité du 2026-09-29, checkClientOwner) : ici graal-api, qui lance le run. Sans
            // lui, chaque échéance tombait en 400 MISSING_OWNER (mesuré sur dev le 2026-09-30).
            run.setOwner(SystemAuthentications.SUBJECT);
            run.setMetadata(metadata);
            fired = tenant.flatMap(t -> this.jobManagerInputPort.createRunForJob(t, planned.jobId(), run))
                    .map(r -> new Fired(PlannedJob.JOB, planned.jobId(), r.getId(), logicalDate));
        }
        return SystemAuthentications.runAsSystem(fired, planned.tenantId(), this.issuers);
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("planificateur : coupé (graal.system.planner.enabled=false)");
            return;
        }
        log.info("planificateur : tic toutes les {}, {} échéance(s) au plus par tic, rattrapage sur {}", this.interval,
                this.batch, this.catchUpWindow);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                // onBackpressureDrop : un tic encore en cours fait sauter le suivant, il ne s'empile pas.
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("planificateur : tic en échec", e);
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
