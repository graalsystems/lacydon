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
    public void theEndOfARunIsMeasuredWithItsWait() {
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
        // An event that is not an end is not counted, and reads nothing.
        this.eventManager.recordFinished(this.tenant, started, job, run).block();

        assertEquals(1.0, registry.get("graal.runs.finished").tag("type", "bash").tag("status", "complete").counter().count());
        assertEquals(300.0, registry.get("graal.runs.duration").tag("status", "complete").timer().totalTime(java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(45.0, registry.get("graal.runs.queue").tag("status", "complete").timer().totalTime(java.util.concurrent.TimeUnit.SECONDS));
        Mockito.verify(this.eventRepositoryAdapter).findEventsForObjectTypeAndId(this.tenant, "run", "run-1");
    }

    @Test
    public void anUnreadableStartDoesNotPreventCountingTheEnd() {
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
                .thenReturn(reactor.core.publisher.Flux.error(new IllegalStateException("base unavailable")));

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
        // 2026-10-26: billed from STARTUP (50 min), not from creation (1 h, queue included).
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
        // No egress usage (createUsage in the singular): verifyNoMoreInteractions guards it in @AfterEach.
        Mockito.verify(this.instantFactory).now();
    }

    /**
     * End of a run without any ERROR in the log, and without asking for the {@code egress} series.
     *
     * <p>Before the fix (2026-10-19), {@code processEvent} asked {@code getMetricsForRun} for the {@code egress}
     * series; {@code ResourceMetrics.require} only accepts {@code cpu} and
     * {@code memory}, so every run end logged "Can not create egress usage" at ERROR
     * with its stack, without billing anything. Outgoing traffic is not measured: the call is removed, and
     * with it the dependency on {@link MetricRepositoryAdapter} — {@code getMetricsForRun(…, "egress", …)}
     * can no longer be called, which the test checks on the constructors.</p>
     */
    @Test
    public void processEvent_runEndWithoutEgressNorErrorInTheLog() {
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
                .as("no ERROR at the end of a run (before: 'Can not create egress usage' on every run)")
                .noneMatch(e -> e.getLevel() == Level.ERROR);
        assertThat(java.util.Arrays.stream(EventManager.class.getDeclaredConstructors())
                .flatMap(c -> java.util.Arrays.stream(c.getParameterTypes())))
                .as("EventManager no longer depends on the metrics port: the egress series can no longer be requested")
                .doesNotContain(MetricRepositoryAdapter.class);
    }

    /**
     * Both effects are awaited, even when one finishes BEFORE the others.
     *
     * <p>This is the second, subtler defect: {@code Mono.zip} wants a value from each source, but
     * a {@code Mono<Void>} completes <em>without emitting</em>. As soon as the first one completed, zip
     * cancelled the two others. Here the notification is deliberately DELAYED: with {@code zip}
     * it was cancelled by the instance usage, which completes right away; with {@link Mono#when}
     * it takes place.</p>
     */
    @Test
    public void processEvent_awaitsBothEffectsEvenWhenOneIsSlower() {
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

        java.util.concurrent.atomic.AtomicBoolean notified = new java.util.concurrent.atomic.AtomicBoolean(false);

        Mockito.when(this.instantFactory.now()).thenReturn(now);
        Mockito.when(this.usageRepositoryAdapter.createUsages(Mockito.eq(this.tenant), Mockito.anyList()))
                .thenReturn(Mono.just(List.of()));
        Mockito.when(this.notificationRepositoryAdapter.completeJobRun(this.tenant, run.getOwner(), job, run))
                .thenReturn(Mono.delay(Duration.ofMillis(120))
                        .doOnNext(x -> notified.set(true))
                        .then());

        this.eventManager.processEvent(this.tenant, event, job, run, event.getObjectId(), event.getObjectType())
                .block();

        assertThat(notified).as("did the notification, slower than the usage, happen?").isTrue();
    }

    @Test
    public void aFailureNotifiesThroughOnFailureAndNotOnSuccess() {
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
    @DisplayName("a failing WORKFLOW notifies its on_failure (before 2026-10-10: Mono.zip canceled the effect, nothing was sent)")
    public void aWorkflowFailureNotifiesThroughOnFailure() {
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
        // 2026-10-26: billed from STARTUP (50 min), not from creation (1 h, queue included).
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

        // DISTRIBUTED Spark (numberExecutors >= 2, ADR 0047): the driver at the instanceType size, and the
        // three workers at that of executorInstanceType. The master, of fixed size, is not billed.
        assertThat(instanceTypes).hasSize(2)
                .containsEntry("standard_1", 1)
                .containsEntry("standard_2", 3);

        options.setNumberExecutors(1);
        // LOCAL Spark (D1): a single pod, sized by instanceType.
        assertThat(EventManager.getInstanceTypes(job)).hasSize(1).containsEntry("standard_1", 1);

    }

    @Test
    public void takeRetainedRemovesTheBigPayloadsFromTheEvent() {
        Event event = new Event();
        graal.systems.core.Metadata metadata = new graal.systems.core.Metadata();
        metadata.set("status", "complete");
        metadata.set(graal.systems.system.port.RunRetentionManagerInputPort.LOG, "line 1\nline 2");
        metadata.set(graal.systems.system.port.RunRetentionManagerInputPort.REPORT, Map.of("steps", List.of()));
        event.setMetadata(metadata);

        Object[] retained = EventManager.takeRetained(event);

        assertThat(retained[0]).isEqualTo("line 1\nline 2");
        assertThat(retained[1]).isEqualTo(Map.of("steps", List.of()));
        // the stored event stays light: no more than the status
        assertThat(event.getMetadata().any()).containsOnlyKeys("status");
        assertThat(EventManager.takeRetained(new Event())).containsExactly(null, null);
    }

    @Test
    @DisplayName("ADR 0111: the duration is set by the server at the end, from the effective start")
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
    @DisplayName("ADR 0111: no duration for an event that does not end, nor for an end before the start")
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
