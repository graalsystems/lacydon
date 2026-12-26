package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.ApiConfiguration;
import graal.systems.system.IdempotentCreation.Outcome;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The HTTP wiring of compute delegated to an agent: the external reference of a run ({@code external_ref}) and
 * the {@code Idempotency-Key} header of {@code POST /jobs/{id}/runs} and {@code POST /projects/{id}/jobs}. The
 * reservation logic is that of {@code IdempotentCreationManagerTest}; here, what the handler does with it.
 */
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
class ComputeDelegationHandlerTests extends BaseHanderTests {

    static final String RUNS = Constants.V1 + "/jobs/job-1/runs";

    @Autowired
    WebTestClient web;

    Tenant tenant;

    @BeforeEach
    void before() {
        Mockito.reset(this.jobManagerInputPort, this.tenantWebArgumentResolver, this.idempotentCreationInputPort, this.projectManagerInputPort);
        this.tenant = new Tenant();
        this.tenant.setId("t1");
        when(this.tenantWebArgumentResolver.getTenant(any())).thenReturn(Mono.just(this.tenant));
    }

    static JobRun run(String id, String externalRef) {
        JobRun run = new JobRun();
        run.setId(id);
        run.setJobId("job-1");
        run.setName("n");
        run.setExternalRef(externalRef);
        run.setCreated(Instant.parse("2026-12-05T10:00:00Z"));
        run.setUpdated(Instant.parse("2026-12-05T10:00:00Z"));
        return run;
    }

    WebTestClient.RequestHeadersSpec<?> launch(String body, String... headers) {
        WebTestClient.RequestBodySpec spec = this.web.post().uri(RUNS)
                .accept(Constants.DATA_JOB_RUN).contentType(Constants.DATA_JOB_RUN);
        for (int i = 0; i < headers.length; i += 2) {
            spec = spec.header(headers[i], headers[i + 1]);
        }
        return spec.bodyValue(body);
    }

    @Test
    @DisplayName("external_ref set at launch: passed to the handler and returned in the created run (201)")
    void theExternalRefReachesTheManagerAndComesBack() {
        when(this.jobManagerInputPort.createRunForJob(eq(this.tenant), eq("job-1"), any()))
                .thenAnswer(call -> Mono.just(run("run-1", ((JobRun) call.getArgument(2)).getExternalRef())));

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"request:org/proj-42\"}")
                .exchange()
                .expectStatus().isCreated()
                .expectBody().jsonPath("$.external_ref").isEqualTo("request:org/proj-42");

        ArgumentCaptor<JobRun> sent = ArgumentCaptor.forClass(JobRun.class);
        verify(this.jobManagerInputPort).createRunForJob(eq(this.tenant), eq("job-1"), sent.capture());
        assertThat(sent.getValue().getExternalRef()).isEqualTo("request:org/proj-42");
        verify(this.idempotentCreationInputPort, never()).execute(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("without external_ref: the returned run does not have the field (backward compatible byte for byte)")
    void withoutExternalRefTheFieldIsAbsent() {
        when(this.jobManagerInputPort.createRunForJob(eq(this.tenant), eq("job-1"), any())).thenReturn(Mono.just(run("run-1", null)));

        byte[] body = launch("{\"name\":\"n\",\"infrastructure_id\":\"i\"}").exchange().expectStatus().isCreated()
                .expectBody().returnResult().getResponseBody();

        assertThat(new String(body)).doesNotContain("external_ref");
    }

    @Test
    @DisplayName("external_ref of 257 characters: 400 EXTERNAL_REF_INVALID, no launch")
    void anOversizedExternalRefIsRefused() {
        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"" + "x".repeat(257) + "\"}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("EXTERNAL_REF_INVALID");
        verify(this.jobManagerInputPort, never()).createRunForJob(any(), any(), any());
    }

    @Test
    @DisplayName("Idempotency-Key: first request 201, the resource has just been created")
    void aFirstIdempotentRequestIsCreated() {
        when(this.idempotentCreationInputPort.execute(eq(this.tenant), any(), eq("createRunForJob"), eq("key-1"), any(), any(), any()))
                .thenReturn(Mono.just(new Outcome.Created<>(run("run-1", "r"))));

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"r\"}", "Idempotency-Key", "key-1")
                .exchange()
                .expectStatus().isCreated()
                .expectHeader().doesNotExist("Idempotent-Replayed")
                .expectBody().jsonPath("$.id").isEqualTo("run-1");
    }

    @Test
    @DisplayName("Idempotency-Key replayed: 200, Idempotent-Replayed, Location and the SAME run")
    void aReplayReturnsTheExistingRun() {
        when(this.idempotentCreationInputPort.execute(eq(this.tenant), any(), eq("createRunForJob"), eq("key-1"), any(), any(), any()))
                .thenReturn(Mono.just(new Outcome.Replayed<>(run("run-1", "r"))));

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"r\"}", "Idempotency-Key", "key-1")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Idempotent-Replayed", "true")
                .expectHeader().value("Location", location -> assertThat(location).endsWith("/jobs/job-1/runs/run-1"))
                .expectBody().jsonPath("$.id").isEqualTo("run-1");
    }

    @Test
    @DisplayName("first request still in progress: 409 IDEMPOTENCY_KEY_IN_PROGRESS with Retry-After")
    void aRequestInFlightAnswersConflictWithRetryAfter() {
        when(this.idempotentCreationInputPort.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.just(new Outcome.InProgress<>(2)));

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\"}", "Idempotency-Key", "key-1")
                .exchange()
                .expectStatus().isEqualTo(409)
                .expectHeader().valueEquals("Retry-After", "2")
                .expectBody().jsonPath("$.code").isEqualTo("IDEMPOTENCY_KEY_IN_PROGRESS");
    }

    @Test
    @DisplayName("the key designates (job, external_ref): the fingerprint changes with either one")
    void theFingerprintCoversTheJobAndTheExternalRef() {
        when(this.idempotentCreationInputPort.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.just(new Outcome.Created<>(run("run-1", "a"))));

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"a\"}", "Idempotency-Key", "k").exchange().expectStatus().isCreated();
        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"b\"}", "Idempotency-Key", "k").exchange().expectStatus().isCreated();

        ArgumentCaptor<String> fingerprints = ArgumentCaptor.forClass(String.class);
        verify(this.idempotentCreationInputPort, Mockito.times(2))
                .execute(any(), any(), eq("createRunForJob"), eq("k"), fingerprints.capture(), any(), any());
        assertThat(fingerprints.getAllValues()).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the execution passed to the handler launches the run; the replay reads the run by its identifier")
    void theFunctionsHandedToTheManagerLaunchAndFind() {
        when(this.jobManagerInputPort.createRunForJob(eq(this.tenant), eq("job-1"), any())).thenReturn(Mono.just(run("run-1", "r")));
        when(this.jobManagerInputPort.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(run("run-1", "r")));
        when(this.idempotentCreationInputPort.execute(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    Function<String, Mono<JobRun>> create = call.getArgument(5);
                    Function<String, Mono<JobRun>> find = call.getArgument(6);
                    return create.apply("run-1").then(find.apply("run-1")).map(Outcome.Replayed::new);
                });

        launch("{\"name\":\"n\",\"infrastructure_id\":\"i\",\"external_ref\":\"r\"}", "Idempotency-Key", "k")
                .exchange().expectStatus().isOk();

        verify(this.jobManagerInputPort).createRunForJob(eq(this.tenant), eq("job-1"), any());
        verify(this.jobManagerInputPort).findRunByJobIdAndRunId(this.tenant, "job-1", "run-1");
    }

    @Test
    @DisplayName("invalid Idempotency-Key (space, too long, repeated): 400 INVALID_IDEMPOTENCY_KEY before anything")
    void anInvalidKeyIsRefusedBeforeAnything() {
        launch("{\"name\":\"n\"}", "Idempotency-Key", "a b").exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("INVALID_IDEMPOTENCY_KEY");
        launch("{\"name\":\"n\"}", "Idempotency-Key", "x".repeat(256)).exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("INVALID_IDEMPOTENCY_KEY");
        launch("{\"name\":\"n\"}", "Idempotency-Key", "k1", "Idempotency-Key", "k2").exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("INVALID_IDEMPOTENCY_KEY");
        verify(this.idempotentCreationInputPort, never()).execute(any(), any(), any(), any(), any(), any(), any());
        verify(this.jobManagerInputPort, never()).createRunForJob(any(), any(), any());
    }

    @Test
    @DisplayName("GET /jobs/{id}/runs?external_ref=: only the runs of this reference")
    void theRunListFiltersOnTheExternalRef() {
        when(this.jobManagerInputPort.findRunsByJobId(this.tenant, "job-1"))
                .thenReturn(Flux.just(run("run-1", "request:a/1"), run("run-2", "request:a/2"), run("run-3", null)));

        this.web.get().uri(RUNS + "?external_ref=request:a/2").accept(Constants.DATA_JOB_RUN).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].id").isEqualTo("run-2")
                .jsonPath("$[0].external_ref").isEqualTo("request:a/2");

        this.web.get().uri(RUNS).accept(Constants.DATA_JOB_RUN).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(3);
    }

    @Test
    @DisplayName("GET /runs?external_ref= and GET /projects/{id}/runs?external_ref=: the filter reaches the handler")
    void theLatestRunListsPassTheFilterDown() {
        when(this.jobManagerInputPort.findLatestRuns(this.tenant, 5, Optional.empty(), Optional.of("request:a/1"))).thenReturn(Flux.empty());
        Project project = new Project();
        project.setId("p1");
        when(this.projectManagerInputPort.findProjectById(this.tenant, "p1")).thenReturn(Mono.just(project));
        when(this.jobManagerInputPort.findLatestRunsByProject(this.tenant, project, 5, Optional.of("failed"), Optional.of("request:a/1")))
                .thenReturn(Flux.empty());

        this.web.get().uri(Constants.V1 + "/runs?number=5&external_ref=request:a/1").accept(Constants.DATA_RUN_WITH_JOB).exchange()
                .expectStatus().isOk();
        this.web.get().uri(Constants.V1 + "/projects/p1/runs?number=5&status=failed&external_ref=request:a/1").accept(Constants.DATA_RUN_WITH_JOB).exchange()
                .expectStatus().isOk();

        verify(this.jobManagerInputPort).findLatestRuns(this.tenant, 5, Optional.empty(), Optional.of("request:a/1"));
        verify(this.jobManagerInputPort).findLatestRunsByProject(this.tenant, project, 5, Optional.of("failed"), Optional.of("request:a/1"));
    }

    @Test
    @DisplayName("external_ref filter too long: 400 EXTERNAL_REF_INVALID, nothing is read")
    void anOversizedFilterIsRefused() {
        this.web.get().uri(Constants.V1 + "/runs?number=5&external_ref=" + "x".repeat(300)).accept(Constants.DATA_RUN_WITH_JOB).exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("EXTERNAL_REF_INVALID");
        verify(this.jobManagerInputPort, never()).findLatestRuns(any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST /projects/{id}/jobs with Idempotency-Key: replay = 200 + Idempotent-Replayed and the same job")
    void aJobCreationIsIdempotentToo() {
        Project project = new Project();
        project.setId("p1");
        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "p1")).thenReturn(Mono.just(project));
        Job job = new Job();
        job.setId("job-9");
        job.setName("compute");
        when(this.idempotentCreationInputPort.execute(eq(this.tenant), any(), eq("createJobForProject"), eq("key-j"), any(), any(), any()))
                .thenReturn(Mono.just(new Outcome.Created<>(job)), Mono.just(new Outcome.Replayed<>(job)));
        String body = "{\"name\":\"compute\",\"options\":{\"type\":\"bash\"}}";

        for (boolean replay : new boolean[]{false, true}) {
            WebTestClient.ResponseSpec response = this.web.post().uri(Constants.V1 + "/projects/p1/jobs")
                    .accept(Constants.DATA_JOB).contentType(Constants.DATA_JOB).header("Idempotency-Key", "key-j")
                    .bodyValue(body).exchange();
            if (replay) {
                response.expectStatus().isOk().expectHeader().valueEquals("Idempotent-Replayed", "true")
                        .expectHeader().value("Location", l -> assertThat(l).endsWith("/jobs/job-9"));
            } else {
                response.expectStatus().isCreated().expectHeader().doesNotExist("Idempotent-Replayed");
            }
            response.expectBody().jsonPath("$.id").isEqualTo("job-9");
        }
        verify(this.jobManagerInputPort, never()).createJob(any(), any(), any());
    }

    @Test
    @DisplayName("POST /projects/{id}/jobs without a key: the previous path, without a reservation")
    void withoutAKeyAJobIsCreatedAsBefore() {
        Project project = new Project();
        project.setId("p1");
        when(this.projectManagerInputPort.findProjectToEdit(this.tenant, "p1")).thenReturn(Mono.just(project));
        Job job = new Job();
        job.setId("job-9");
        when(this.jobManagerInputPort.createJob(eq(this.tenant), eq(project), any())).thenReturn(Mono.just(job));

        this.web.post().uri(Constants.V1 + "/projects/p1/jobs").accept(Constants.DATA_JOB).contentType(Constants.DATA_JOB)
                .bodyValue("{\"name\":\"compute\",\"options\":{\"type\":\"bash\"}}").exchange()
                .expectStatus().isCreated();

        verify(this.idempotentCreationInputPort, never()).execute(any(), any(), any(), any(), any(), any(), any());
    }
}
