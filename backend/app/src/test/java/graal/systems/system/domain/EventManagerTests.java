package graal.systems.system.domain;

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

import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.port.NotificationManagerInputPort;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

@ExtendWith(MockitoExtension.class)
public class EventManagerTests {

    @Mock
    private EventRepositoryAdapter eventRepositoryAdapter;
    @Mock
    private JobRepositoryAdapter jobRepositoryAdapter;
    @Mock
    private WorkflowRepositoryAdapter workflowRepositoryAdapter;
    @Mock
    private NotificationManagerInputPort notificationManagerInputPort;
    @Mock
    private UsageRepositoryAdapter usageRepositoryAdapter;
    @Mock
    private NotificationRepositoryAdapter notificationRepositoryAdapter;
    @Mock
    private RbacService rbacService;
    @Mock
    private InstantFactory instantFactory;
    @Mock
    private graal.systems.system.port.LineageManagerInputPort lineageManagerInputPort;
    @Mock
    private graal.systems.system.port.LowCodePreviewManagerInputPort lowCodePreviewManagerInputPort;
    @Mock
    private graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;

    private EventManager eventManager;

    private Logger logger;
    private ListAppender<ILoggingEvent> logs;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.instantFactory,
                this.eventRepositoryAdapter,
                this.jobRepositoryAdapter,
                this.workflowRepositoryAdapter,
                this.notificationManagerInputPort,
                this.usageRepositoryAdapter,
                this.notificationRepositoryAdapter,
                this.rbacService);
        this.eventManager = new EventManager(
                this.instantFactory,
                this.eventRepositoryAdapter,
                this.jobRepositoryAdapter,
                this.workflowRepositoryAdapter,
                this.notificationManagerInputPort,
                this.usageRepositoryAdapter,
                this.notificationRepositoryAdapter,
                this.rbacService,
                this.lineageManagerInputPort,
                this.lowCodePreviewManagerInputPort,
                this.runRetentionManagerInputPort);
        this.tenant = new Tenant();
        this.logger = (Logger) LoggerFactory.getLogger(EventManager.class);
        this.logs = new ListAppender<>();
        this.logs.start();
        this.logger.addAppender(this.logs);
        Mockito.lenient().when(this.lowCodePreviewManagerInputPort.completePreview(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(reactor.core.publisher.Mono.empty());
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.instantFactory,
                this.eventRepositoryAdapter,
                this.jobRepositoryAdapter,
                this.workflowRepositoryAdapter,
                this.notificationManagerInputPort,
                this.usageRepositoryAdapter,
                this.notificationRepositoryAdapter,
                this.rbacService);
        this.logger.detachAppender(this.logs);
    }

    @Test
    public void laFinDUnRunEstMesureeAvecSonAttente() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        this.eventManager.setMeterRegistry(registry);
        Instant created = Instant.parse("2026-10-19T10:00:00Z");
        Job job = new Job();
        job.setOptions(new BashOptions());
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setCreated(created);
        Event started = new Event();
        started.setType("started");
        started.setAt(created.plusSeconds(45));
        Event complete = new Event();
        complete.setType("complete");
        complete.setObjectType("run");
        complete.setObjectId("run-1");
        complete.setAt(created.plusSeconds(300));
        Mockito.when(this.eventRepositoryAdapter.findEventsForObjectTypeAndId(this.tenant, "run", "run-1"))
                .thenReturn(reactor.core.publisher.Flux.just(started, complete));

        this.eventManager.recordFinished(this.tenant, complete, job, run).block();
        // Un événement qui n'est pas une fin n'est pas compté, et ne lit rien.
        this.eventManager.recordFinished(this.tenant, started, job, run).block();

        assertEquals(1.0, registry.get("graal.runs.finished").tag("type", "bash").tag("status", "complete").counter().count());
        assertEquals(300.0, registry.get("graal.runs.duration").tag("status", "complete").timer().totalTime(java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(45.0, registry.get("graal.runs.queue").tag("status", "complete").timer().totalTime(java.util.concurrent.TimeUnit.SECONDS));
        Mockito.verify(this.eventRepositoryAdapter).findEventsForObjectTypeAndId(this.tenant, "run", "run-1");
    }

    @Test
    public void unDebutIllisibleNEmpechePasDeCompterLaFin() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        this.eventManager.setMeterRegistry(registry);
        Job job = new Job();
        job.setOptions(new BashOptions());
        JobRun run = new JobRun();
        run.setCreated(Instant.parse("2026-10-19T10:00:00Z"));
        Event failed = new Event();
        failed.setType("failed");
        failed.setObjectType("run");
        failed.setObjectId("run-2");
        failed.setAt(Instant.parse("2026-10-19T10:01:00Z"));
        Mockito.when(this.eventRepositoryAdapter.findEventsForObjectTypeAndId(this.tenant, "run", "run-2"))
                .thenReturn(reactor.core.publisher.Flux.error(new IllegalStateException("base indisponible")));

        this.eventManager.recordFinished(this.tenant, failed, job, run).block();

        assertEquals(1.0, registry.get("graal.runs.finished").tag("status", "failed").counter().count());
        assertEquals(null, registry.find("graal.runs.queue").timer());
        Mockito.verify(this.eventRepositoryAdapter).findEventsForObjectTypeAndId(this.tenant, "run", "run-2");
    }

    @Test
    public void processEvent() {

        this.tenant.setName("Le tenant");
        this.tenant.setId("tenant-1");

        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("project-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("instance-type-1");
        job.setOptions(options);

        Instant now = Instant.now();

        JobRun run = new JobRun();
        run.setId("run-1");
        run.setInfrastructureId("infra-1");
        run.setJobId(job.getId());
        run.setCreated(now.minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS));
        // 2026-10-26 : facturé depuis le DÉMARRAGE (50 min), pas depuis la création (1 h, file d'attente comprise).
        run.setStartedAt(now.minus(50, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));
        run.setUpdated(now.minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));

        Event event = new Event();
        event.setTenantId(this.tenant.getId());
        event.setType("complete");
        event.setObjectId(run.getId());
        event.setObjectType(job.getId());

        Usage expectedInstanceUsage = new Usage();
        expectedInstanceUsage.setProductReference("instance-type-1");
        expectedInstanceUsage.setCreated(now);
        expectedInstanceUsage.setQuantity(50L); // usage in minutes
        expectedInstanceUsage.setProductType(ProductType.INSTANCE);
        expectedInstanceUsage.setDimensions(Map.of(EventManager.PROJECT_ID, job.getProjectId(), EventManager.JOB_ID, job.getId(), EventManager.RUN_ID, run.getId(), "instances", "1"));

        Mockito.when(this.instantFactory.now()).thenReturn(now);
        Mockito.when(this.notificationRepositoryAdapter.completeJobRun(this.tenant, run.getOwner(), job, run)).thenReturn(Mono.just(true).then());
        Mockito.when(this.usageRepositoryAdapter.createUsages(this.tenant, List.of(expectedInstanceUsage))).thenReturn(Mono.just(List.of(expectedInstanceUsage)));

        this.eventManager.processEvent(this.tenant, event, job, run, event.getObjectId(), event.getObjectType())
                .block();

        Mockito.verify(this.notificationRepositoryAdapter).completeJobRun(this.tenant, run.getOwner(), job, run);
        Mockito.verify(this.usageRepositoryAdapter).createUsages(this.tenant, List.of(expectedInstanceUsage));
        // Aucun usage d'egress (createUsage au singulier) : verifyNoMoreInteractions le garde en @AfterEach.
        Mockito.verify(this.instantFactory).now();
    }

    /**
     * Fin de run sans aucun ERROR au journal, et sans demande de la serie {@code egress}.
     *
     * <p>Avant correctif (2026-10-19), {@code processEvent} demandait la serie {@code egress} a
     * {@code getMetricsForRun} ; {@code ResourceMetrics.require} n'accepte que {@code cpu} et
     * {@code memory}, donc chaque fin de run journalisait « Can not create egress usage » en ERROR
     * avec sa pile, sans rien facturer. Le trafic sortant n'est pas mesure : l'appel est retire, et
     * avec lui la dependance a {@link MetricRepositoryAdapter} — {@code getMetricsForRun(…, "egress", …)}
     * ne peut plus etre appele, ce que le test verifie sur les constructeurs.</p>
     */
    @Test
    public void processEvent_finDeRunSansEgressNiErreurAuJournal() {
        this.tenant.setName("Le tenant");
        this.tenant.setId("tenant-1");

        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("project-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("instance-type-1");
        job.setOptions(options);

        Instant now = Instant.now();
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setInfrastructureId("infra-1");
        run.setJobId(job.getId());
        run.setCreated(now.minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS));
        run.setStartedAt(now.minus(50, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));
        run.setUpdated(now.minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));

        Event event = new Event();
        event.setTenantId(this.tenant.getId());
        event.setType("complete");
        event.setObjectId(run.getId());
        event.setObjectType(job.getId());

        Mockito.when(this.instantFactory.now()).thenReturn(now);
        Mockito.when(this.notificationRepositoryAdapter.completeJobRun(this.tenant, run.getOwner(), job, run))
                .thenReturn(Mono.empty());
        Mockito.when(this.usageRepositoryAdapter.createUsages(Mockito.eq(this.tenant), Mockito.anyList()))
                .thenReturn(Mono.just(List.of()));

        this.eventManager.processEvent(this.tenant, event, job, run, event.getObjectId(), event.getObjectType())
                .block();

        Mockito.verify(this.usageRepositoryAdapter).createUsages(Mockito.eq(this.tenant), Mockito.argThat(
                (List<Usage> usages) -> usages.size() == 1 && usages.get(0).getProductType() == ProductType.INSTANCE));
        Mockito.verify(this.notificationRepositoryAdapter).completeJobRun(this.tenant, run.getOwner(), job, run);
        Mockito.verify(this.usageRepositoryAdapter, Mockito.never()).createUsage(Mockito.any(), Mockito.any());
        Mockito.verify(this.instantFactory).now();
        assertThat(this.logs.list)
                .as("aucun ERROR en fin de run (avant : « Can not create egress usage » a chaque run)")
                .noneMatch(e -> e.getLevel() == Level.ERROR);
        assertThat(java.util.Arrays.stream(EventManager.class.getDeclaredConstructors())
                .flatMap(c -> java.util.Arrays.stream(c.getParameterTypes())))
                .as("EventManager ne depend plus du port des metriques : la serie egress ne peut plus etre demandee")
                .doesNotContain(MetricRepositoryAdapter.class);
    }

    /**
     * Les deux effets sont attendus, meme quand l'un se termine AVANT les autres.
     *
     * <p>C'est le second defaut, plus subtil : {@code Mono.zip} veut une valeur de chaque source, or
     * un {@code Mono<Void>} se termine <em>sans emettre</em>. Des que la premiere se terminait, zip
     * annulait les deux autres. Ici la notification est volontairement RETARDEE : avec {@code zip}
     * elle etait annulee par l'usage d'instance, qui se termine tout de suite ; avec {@link Mono#when}
     * elle a lieu.</p>
     */
    @Test
    public void processEvent_attendLesDeuxEffetsMemeQuandLUnEstPlusLent() {
        this.tenant.setName("Le tenant");
        this.tenant.setId("tenant-1");

        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("project-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("instance-type-1");
        job.setOptions(options);

        Instant now = Instant.now();
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setInfrastructureId("infra-1");
        run.setJobId(job.getId());
        run.setCreated(now.minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS));
        run.setStartedAt(now.minus(50, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));
        run.setUpdated(now.minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));

        Event event = new Event();
        event.setTenantId(this.tenant.getId());
        event.setType("complete");
        event.setObjectId(run.getId());
        event.setObjectType(job.getId());

        java.util.concurrent.atomic.AtomicBoolean notifiee = new java.util.concurrent.atomic.AtomicBoolean(false);

        Mockito.when(this.instantFactory.now()).thenReturn(now);
        Mockito.when(this.usageRepositoryAdapter.createUsages(Mockito.eq(this.tenant), Mockito.anyList()))
                .thenReturn(Mono.just(List.of()));
        Mockito.when(this.notificationRepositoryAdapter.completeJobRun(this.tenant, run.getOwner(), job, run))
                .thenReturn(Mono.delay(Duration.ofMillis(120))
                        .doOnNext(x -> notifiee.set(true))
                        .then());

        this.eventManager.processEvent(this.tenant, event, job, run, event.getObjectId(), event.getObjectType())
                .block();

        assertThat(notifiee).as("la notification, plus lente que l'usage, a-t-elle eu lieu ?").isTrue();
    }

    @Test
    public void unEchecNotifieParOnFailureEtPasParOnSuccess() {
        Job job = new Job();
        Notifications notifications = new Notifications();
        List<Notification> onFailure = List.of(new WebHookNotification());
        List<Notification> onSuccess = List.of(new MailNotification());
        notifications.setOnFailure(onFailure);
        notifications.setOnSuccess(onSuccess);
        job.setNotifications(notifications);
        JobRun run = new JobRun();
        Event failed = new Event();
        failed.setType(EventManager.FAILED);
        Event complete = new Event();
        complete.setType(EventManager.COMPLETE);

        this.eventManager.notify(this.tenant, failed, job, run).block();
        this.eventManager.notify(this.tenant, complete, job, run).block();

        Mockito.verify(this.notificationManagerInputPort).onFailure(onFailure, this.tenant, job, run);
        Mockito.verify(this.notificationManagerInputPort).onSuccess(onSuccess, this.tenant, job, run);
    }

    @Test
    @DisplayName("l'échec d'un WORKFLOW notifie ses on_failure (avant le 2026-10-10 : Mono.zip annulait l'effet, rien ne partait)")
    public void unEchecDeWorkflowNotifieParOnFailure() {
        graal.systems.system.Workflow workflow = new graal.systems.system.Workflow();
        Notifications notifications = new Notifications();
        List<Notification> onFailure = List.of(new WebHookNotification());
        notifications.setOnFailure(onFailure);
        workflow.setNotifications(notifications);
        graal.systems.system.WorkflowRun run = new graal.systems.system.WorkflowRun();
        Event failed = new Event();
        failed.setType(EventManager.FAILED);

        this.eventManager.notify(this.tenant, failed, workflow, run).block();

        Mockito.verify(this.notificationManagerInputPort).onFailure(onFailure, this.tenant, workflow, run);
    }

    @Test
    public void createInstanceUsage() {

        this.tenant.setName("Le tenant");
        this.tenant.setId("tenant-1");

        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("project-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("instance-type-1");
        job.setOptions(options);

        Instant now = Instant.now();

        JobRun run = new JobRun();
        run.setId("run-1");
        run.setJobId(job.getId());
        run.setCreated(now.minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS));
        // 2026-10-26 : facturé depuis le DÉMARRAGE (50 min), pas depuis la création (1 h, file d'attente comprise).
        run.setStartedAt(now.minus(50, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));
        run.setUpdated(now.minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS));

        Event event = new Event();
        event.setTenantId(this.tenant.getId());
        event.setType("complete");
        event.setObjectId(run.getId());
        event.setObjectType(job.getId());

        Usage expectedInstanceUsage = new Usage();
        expectedInstanceUsage.setProductReference("instance-type-1");
        expectedInstanceUsage.setCreated(now);
        expectedInstanceUsage.setQuantity(50L); // usage in minutes
        expectedInstanceUsage.setProductType(ProductType.INSTANCE);
        expectedInstanceUsage.setDimensions(Map.of(EventManager.PROJECT_ID, job.getProjectId(), EventManager.JOB_ID, job.getId(), EventManager.RUN_ID, run.getId(), "instances", "1"));

        Mockito.when(this.instantFactory.now()).thenReturn(now);
        Mockito.when(this.usageRepositoryAdapter.createUsages(this.tenant, List.of(expectedInstanceUsage))).thenReturn(Mono.just(List.of(expectedInstanceUsage)));

        this.eventManager.createInstanceUsage(event, this.tenant, event.getObjectId(), event.getObjectType(), job, run)
                .block();

        Mockito.verify(this.instantFactory).now();
        Mockito.verify(this.usageRepositoryAdapter).createUsages(this.tenant, List.of(expectedInstanceUsage));
    }

    @Test
    public void computeUsageForDuration() {

        // At least one minute even for 1 seconds
        assertThat(EventManager.computeUsageForDuration(Duration.of(1, ChronoUnit.SECONDS))).isEqualTo(1);

        assertThat(EventManager.computeUsageForDuration(Duration.of(61, ChronoUnit.SECONDS))).isEqualTo(2);
    }

    @Test
    public void getInstanceTypes_bash() {

        Job job = new Job();
        BashOptions options = new BashOptions();
        options.setInstanceType("standard_1");
        job.setOptions(options);

        Map<String, Integer> instanceTypes = EventManager.getInstanceTypes(job);

        assertThat(instanceTypes).hasSize(1).containsEntry("standard_1", 1);

    }

    @Test
    public void getInstanceTypes_spark() {

        Job job = new Job();
        SparkOptions options = new SparkOptions();
        options.setInstanceType("standard_1");
        options.setDriverInstanceType("standard_2");
        options.setExecutorInstanceType("standard_2");
        options.setNumberExecutors(3);
        job.setOptions(options);

        Map<String, Integer> instanceTypes = EventManager.getInstanceTypes(job);

        // Spark DISTRIBUÉ (numberExecutors >= 2, ADR 0047) : le driver à la taille d'instanceType, et les
        // trois workers à celle d'executorInstanceType. Le master, de taille fixe, n'est pas facturé.
        assertThat(instanceTypes).hasSize(2)
                .containsEntry("standard_1", 1)
                .containsEntry("standard_2", 3);

        options.setNumberExecutors(1);
        // Spark LOCAL (D1) : un seul pod, dimensionné par instanceType.
        assertThat(EventManager.getInstanceTypes(job)).hasSize(1).containsEntry("standard_1", 1);

    }

    @Test
    public void takeRetainedRemovesTheBigPayloadsFromTheEvent() {
        Event event = new Event();
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("status", "complete");
        metadata.set(graal.systems.system.port.RunRetentionManagerInputPort.LOG, "ligne 1\nligne 2");
        metadata.set(graal.systems.system.port.RunRetentionManagerInputPort.REPORT, Map.of("steps", List.of()));
        event.setMetadata(metadata);

        Object[] retained = EventManager.takeRetained(event);

        assertThat(retained[0]).isEqualTo("ligne 1\nligne 2");
        assertThat(retained[1]).isEqualTo(Map.of("steps", List.of()));
        // l'événement rangé reste léger : plus que le statut
        assertThat(event.getMetadata().any()).containsOnlyKeys("status");
        assertThat(EventManager.takeRetained(new Event())).containsExactly(null, null);
    }

    @Test
    @DisplayName("ADR 0111 : la durée est posée par le serveur à la fin, depuis le démarrage effectif")
    void copyDurationIsServerSide() {
        Instant start = Instant.parse("2026-11-05T10:00:00Z");
        JobRun run = new JobRun();
        run.setCreated(start.minusSeconds(30));
        run.setStartedAt(start);
        Event event = new Event();
        event.setType("complete");
        event.setAt(start.plusMillis(90_500));

        EventManager.copyDuration(event, run, start.plusSeconds(999));

        assertThat(run.getMetadata().any()).containsEntry("duration_seconds", 90.5);
    }

    @Test
    @DisplayName("ADR 0111 : pas de durée pour un événement qui ne termine pas, ni pour une fin avant le début")
    void copyDurationIgnoresOtherEvents() {
        Instant start = Instant.parse("2026-11-05T10:00:00Z");
        JobRun run = new JobRun();
        run.setCreated(start);
        Event running = new Event();
        running.setType("running");
        running.setAt(start.plusSeconds(5));
        EventManager.copyDuration(running, run, start.plusSeconds(10));
        Event backwards = new Event();
        backwards.setType("failed");
        backwards.setAt(start.minusSeconds(5));
        EventManager.copyDuration(backwards, run, start.plusSeconds(10));

        assertThat(run.getMetadata() == null || !run.getMetadata().any().containsKey("duration_seconds")).isTrue();
    }
}
