package graal.systems.system.api;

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

import graal.systems.system.ApiConfiguration;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import graal.systems.system.LogCursor;
import graal.systems.system.LogLines;
import graal.systems.system.LogStreamEvent;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class JobHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private JobHandler jobHandler;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.jobManagerInputPort, this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.jobManagerInputPort, this.tenantWebArgumentResolver);
    }

    @Test
    @DisplayName("Find a job by an id, but not found")
    public void findById_notfound() {

        // Given
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs/1")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"JOB_NOT_FOUND",
                            "message":"Job id 1 doesn't exist"
                        }
                        """)
        ;
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Latest alert deliveries: the list of the port, as snake_case JSON")
    public void findNotificationDeliveries_json() {
        graal.systems.system.NotificationDelivery delivery = new graal.systems.system.NotificationDelivery();
        delivery.setId("d-1");
        delivery.setSourceKind("job");
        delivery.setSourceId("123");
        delivery.setType("webhook");
        delivery.setEvent("run.failed");
        delivery.setOutcome("failed");
        delivery.setAttempts(4);
        delivery.setStatusCode(503);
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.notificationManagerInputPort.findDeliveries(this.tenant, "job", "123")).thenReturn(Flux.just(delivery));

        this.webTestClient.get().uri(getBase() + "/jobs/1/notification-deliveries")
                .accept(org.springframework.http.MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isOk()
                .expectBody().json("""
                        [{"id":"d-1","source_kind":"job","source_id":"123","type":"webhook","event":"run.failed",
                          "outcome":"failed","attempts":4,"status_code":503}]
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Latest alert deliveries of a job not found (or without read permission): explicit 404, port never called")
    public void findNotificationDeliveries_notFound() {
        Mockito.reset(this.notificationManagerInputPort);
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "2")).thenReturn(Mono.empty());

        this.webTestClient.get().uri(getBase() + "/jobs/2/notification-deliveries")
                .accept(org.springframework.http.MediaType.APPLICATION_JSON)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().json("""
                        {"code":"JOB_NOT_FOUND"}
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "2");
        Mockito.verifyNoInteractions(this.notificationManagerInputPort);
    }

    @Test
    @DisplayName("Delete a job by an id")
    public void deleteJobByJobId_json() {

        // Given
        when(this.jobManagerInputPort.deleteJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/jobs/1")
                .exchange();

        // Then
        actions
                .expectStatus().isAccepted();
        Mockito.verify(this.jobManagerInputPort).deleteJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Delete a job by an id, but not found")
    public void deleteJobByJobId_notFound() {

        // Given
        when(this.jobManagerInputPort.deleteJobByJobId(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/jobs/1")
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"JOB_NOT_FOUND",
                            "message":"Job id 1 doesn't exist"
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).deleteJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Find a job by an id, as JSON")
    public void findById_json() {

        // Given
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs/1")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectBody().json("""
                        {
                           "id":"123",
                           "name":"Test",
                           "metadata":{"key1":"value1"},
                           "created":"2018-08-02T13:25:54Z",
                           "updated":"2018-08-02T13:25:54Z"
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Find all jobs, as JSON")
    public void findAllJobs_json() {

        // Given
        when(this.jobManagerInputPort.findJobs(this.tenant, Optional.empty(), PageRequest.of(0, 20))).thenReturn(Mono.just(new PageImpl<>(Arrays.asList(getJob()))));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectBody().json("""
                        {
                            "content": [
                                {
                                    "name":"Test",
                                    "metadata":{"key1":"value1","subobject1":{"subkey1":"subvalue1"}},
                                    "created":"2018-08-02T13:25:54Z",
                                    "updated":"2018-08-02T13:25:54Z"
                                }
                            ]
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobs(this.tenant, Optional.empty(), PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("Find all jobs for type lowcode, as JSON")
    public void findAllJobsForTypeLowcode_json() {

        // Given
        when(this.jobManagerInputPort.findJobs(this.tenant, Optional.of("lowcode"), PageRequest.of(0, 20))).thenReturn(Mono.just(new PageImpl<>(Arrays.asList(getJob()))));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs?type=lowcode")
                .accept(Constants.DATA_JOB)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_JOB)
                .expectBody().json("""
                        {
                            "content": [
                                {
                                    "name":"Test",
                                    "metadata":{"key1":"value1","subobject1":{"subkey1":"subvalue1"}},
                                    "created":"2018-08-02T13:25:54Z",
                                    "updated":"2018-08-02T13:25:54Z"
                                }
                            ]
                        }
                        """);
        Mockito.verify(this.jobManagerInputPort).findJobs(this.tenant, Optional.of("lowcode"), PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("Find all runs for job, as JSON")
    public void findRunsByJobId_json() {

        // Given
        when(this.jobManagerInputPort.findRunsByJobId(this.tenant, "1")).thenReturn(Flux.just(getRun()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/jobs/1/runs")
                .accept(Constants.DATA_JOB_RUN)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_JOB_RUN)
                .expectBody().json("""
                        [
                            {
                                "id":"123",
                                "metadata":{"key1":"value1","subobject1":{"subkey1":"subvalue1"}},
                                "created":"2018-08-02T13:25:54Z",
                                "updated":"2018-08-02T13:25:54Z"
                            }
                        ]
                        """);
        Mockito.verify(this.jobManagerInputPort).findRunsByJobId(this.tenant, "1");
    }

    @Test
    @DisplayName("Debt 36: a low-code run returned without its lowcode_* metadata (list and detail), which stay on the domain object")
    public void lowCodeRunKeysAreNotReturned() {

        // Given
        JobRun run = getRun();
        LowCodeCredentials.RUN_KEYS.forEach(key -> run.getMetadata().set(key, "frozen"));
        when(this.jobManagerInputPort.findRunsByJobId(this.tenant, "1")).thenReturn(Flux.just(run));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "123")).thenReturn(Mono.just(run));

        // When / Then
        this.webTestClient.get().uri(getBase() + "/jobs/1/runs").accept(Constants.DATA_JOB_RUN).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].metadata.key1").isEqualTo("value1")
                .jsonPath("$[0].metadata.lowcode_definition").doesNotExist()
                .jsonPath("$[0].metadata.lowcode_definition_sha256").doesNotExist()
                .jsonPath("$[0].metadata.lowcode_mode").doesNotExist()
                .jsonPath("$[0].metadata.lowcode_identity_id").doesNotExist();
        Mockito.reset(this.tenantWebArgumentResolver);
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
        this.webTestClient.get().uri(getBase() + "/jobs/1/runs/123").accept(Constants.DATA_JOB_RUN).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.created").isEqualTo("2018-08-02T13:25:54Z")
                .jsonPath("$.metadata.subobject1.subkey1").isEqualTo("subvalue1")
                .jsonPath("$.metadata.lowcode_definition").doesNotExist()
                .jsonPath("$.metadata.lowcode_identity_id").doesNotExist();

        org.assertj.core.api.Assertions.assertThat(run.getMetadata().any()).containsKeys(LowCodeCredentials.RUN_KEYS.toArray(String[]::new));
        Mockito.verify(this.jobManagerInputPort).findRunsByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "123");
    }

    // ---- Lots L3 and L4: kept log and run report -----------------------------------------------------

    private JobRun retainedRun() {
        JobRun run = new JobRun();
        run.setId("r1");
        run.setJobId("1");
        return run;
    }

    @Test
    @DisplayName("GET .../logs: the pod is gone, the route returns the kept log (API format, X-Cursor)")
    public void getLogs_fallsBackToTheRetainedLog() {
        Mockito.reset(this.loggingManagerInputPort);
        Job job = getJob();
        JobRun run = retainedRun();
        graal.systems.system.LogEntry entry = new graal.systems.system.LogEntry();
        entry.setAt(Instant.parse("2026-10-21T10:00:00Z"));
        entry.setMessage("end of the kept log");
        entry.setSource("main");
        entry.setLevel("info");
        graal.systems.system.PagedLogs retained = new graal.systems.system.PagedLogs();
        retained.setLogs(Collections.singletonList(entry));
        retained.setCursor("Y3Vyc29y");
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(job));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "r1")).thenReturn(Mono.just(run));
        when(this.loggingManagerInputPort.getLogs(this.tenant, job, run, null)).thenReturn(Mono.just(retained));

        this.webTestClient.get().uri(getBase() + "/jobs/1/runs/r1/logs").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Cursor", "Y3Vyc29y")
                .expectBody().jsonPath("$[0].message").isEqualTo("end of the kept log");

        Mockito.verify(this.loggingManagerInputPort).getLogs(this.tenant, job, run, null);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "r1");
    }

    @Test
    @DisplayName("GET .../report without a declared report: 200, empty lists, snake_case")
    public void getRunReport_withoutReport_isOkWithEmptyLists() {
        Mockito.reset(this.runRetentionManagerInputPort);
        JobRun run = retainedRun();
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "r1")).thenReturn(Mono.just(run));
        when(this.runRetentionManagerInputPort.findReport(this.tenant, run))
                .thenReturn(Mono.just(graal.systems.system.RunReport.empty("r1")));

        this.webTestClient.get().uri(getBase() + "/jobs/1/runs/r1/report").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isOk()
                .expectBody().json("""
                        {"run_id":"r1","available":false,"producer":null,"invocations":[],"steps":[]}
                        """, JsonCompareMode.STRICT);

        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "r1");
    }

    @Test
    @DisplayName("GET .../report: the body is in snake_case, without any notion of a tool")
    public void getRunReport_isSnakeCase() {
        Mockito.reset(this.runRetentionManagerInputPort);
        JobRun run = retainedRun();
        graal.systems.system.RunReport report = graal.systems.system.RunReport.parse("r1", """
                {"producer":"a-tool","invocations":[{"command":"build","exit_code":1,"elapsed":2.5}],
                 "steps":[{"id":"s1","name":"step","kind":"model","status":"error","outcome":"failure",
                           "duration_seconds":1.5,"rows_affected":3,"failures":1,"depends_on":["s0"]}]}
                """);
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "r1")).thenReturn(Mono.just(run));
        when(this.runRetentionManagerInputPort.findReport(this.tenant, run)).thenReturn(Mono.just(report));

        this.webTestClient.get().uri(getBase() + "/jobs/1/runs/r1/report").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.run_id").isEqualTo("r1")
                .jsonPath("$.available").isEqualTo(true)
                .jsonPath("$.invocations[0].exit_code").isEqualTo(1)
                .jsonPath("$.steps[0].duration_seconds").isEqualTo(1.5)
                .jsonPath("$.steps[0].rows_affected").isEqualTo(3)
                .jsonPath("$.steps[0].depends_on[0]").isEqualTo("s0")
                .jsonPath("$.steps[0].outcome").isEqualTo("failure")
                .jsonPath("$.runId").doesNotExist()
                .jsonPath("$.steps[0].durationSeconds").doesNotExist();

        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "r1");
    }

    @Test
    @DisplayName("GET .../report of an unknown run: 404 RUN_NOT_FOUND, the report is not opened")
    public void getRunReport_unknownRun_is404() {
        Mockito.reset(this.runRetentionManagerInputPort);
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "nope")).thenReturn(Mono.empty());

        this.webTestClient.get().uri(getBase() + "/jobs/1/runs/nope/report").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("RUN_NOT_FOUND");

        Mockito.verifyNoInteractions(this.runRetentionManagerInputPort);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "nope");
    }

    @Test
    @DisplayName("GET .../report of an unknown job: 404 JOB_NOT_FOUND")
    public void getRunReport_unknownJob_is404() {
        Mockito.reset(this.runRetentionManagerInputPort);
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "nope")).thenReturn(Mono.empty());

        this.webTestClient.get().uri(getBase() + "/jobs/nope/runs/r1/report").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("JOB_NOT_FOUND");

        Mockito.verifyNoInteractions(this.runRetentionManagerInputPort);
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "nope");
    }

    @Test
    @DisplayName("Live log: status, batches of lines (id = cursor), then end; never buffered")
    public void streamLogs() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        this.jobHandler.setMeterRegistry(meters);
        String since = LogCursor.start().advance(List.of(LogLines.entry(Instant.EPOCH, "driver", "before", "info"))).encode();
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "123")).thenReturn(Mono.just(getRun()));
        when(this.loggingManagerInputPort.streamLogs(Mockito.eq(this.tenant), Mockito.any(), Mockito.any(), Mockito.eq(since)))
                .thenReturn(Flux.just(
                        LogStreamEvent.status("running", false),
                        LogStreamEvent.log("v2.after", List.of(LogLines.entry(Instant.EPOCH, "driver", "hello", "info"))),
                        LogStreamEvent.end("complete")));

        List<ServerSentEvent<String>> events = this.webTestClient.get()
                .uri(getBase() + "/jobs/1/runs/123/logs/stream?cursor=ignored")
                .header("Last-Event-ID", since)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Accel-Buffering", "no")
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {
                })
                .getResponseBody()
                .filter(e -> e.event() != null)
                .collectList()
                .block(Duration.ofSeconds(10));

        assertThat(events).extracting(ServerSentEvent::event).containsExactly("status", "log", "end");
        assertThat(events.get(1).id()).isEqualTo("v2.after");
        assertThat(meters.get("graal.logs.streams").tag("outcome", "opened").counter().count()).isEqualTo(1);
        // The lease is released by the SERVER's doFinally, which may run after the client has seen the end of the stream:
        // read as 1 once on the verify of 2026-10-28. So we wait for it to drop, bounded to 5 s.
        io.micrometer.core.instrument.Gauge open = meters.get("graal.logs.streams.open").gauge();
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (open.value() != 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(open.value()).as("lease returned at the end of the stream").isZero();
        assertThat(events.get(1).data()).contains("hello");
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "123");
    }

    @Test
    @DisplayName("Live log, unreadable cursor: explicit 400, before any byte of the stream")
    public void streamLogs_badCursor() {
        this.webTestClient.get()
                .uri(getBase() + "/jobs/1/runs/123/logs/stream?cursor=@@@")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isBadRequest()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().jsonPath("$.code").isEqualTo("INVALID_LOG_CURSOR");
    }

    @Test
    @DisplayName("Live log, absent run: explicit 404, not an empty stream")
    public void streamLogs_runNotFound() {
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "404")).thenReturn(Mono.empty());

        this.webTestClient.get()
                .uri(getBase() + "/jobs/1/runs/404/logs/stream")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("RUN_NOT_FOUND");
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "404");
    }

    @Test
    @DisplayName("Full log as text: one line per entry, the source when there are several, as an attachment")
    public void downloadLogs() {
        when(this.jobManagerInputPort.findJobByJobId(this.tenant, "1")).thenReturn(Mono.just(getJob()));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "1", "123")).thenReturn(Mono.just(getRun()));
        when(this.loggingManagerInputPort.fullLog(Mockito.eq(this.tenant), Mockito.any(), Mockito.any())).thenReturn(Mono.just(List.of(
                LogLines.entry(Instant.parse("2026-10-19T10:00:00Z"), "driver", "hello", "info"),
                LogLines.entry(Instant.parse("2026-10-19T10:00:01Z"), "worker-0", "hi", "info"))));

        String body = this.webTestClient.get()
                .uri(getBase() + "/jobs/1/runs/123/logs/download")
                .accept(MediaType.TEXT_PLAIN)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"run-123.log\"")
                .expectBody(String.class).returnResult().getResponseBody();

        assertThat(body).isEqualTo("2026-10-19T10:00:00Z [driver] hello\n2026-10-19T10:00:01Z [worker-0] hi\n");
        Mockito.verify(this.jobManagerInputPort).findJobByJobId(this.tenant, "1");
        Mockito.verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "1", "123");
    }

    private Job getJob() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        Job job = new Job();
        job.setId("123");
        job.setCreated(now);
        job.setUpdated(now);
        job.setName("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        job.setMetadata(metadata);
        return job;
    }

    private JobRun getRun() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        JobRun jobRun = new JobRun();
        jobRun.setId("123");
        jobRun.setCreated(now);
        jobRun.setUpdated(now);
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        jobRun.setMetadata(metadata);
        return jobRun;
    }

    private String getBase() {
        return Constants.V1;
    }
}
