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
import graal.systems.system.Experiment;
import graal.systems.system.ExperimentRun;
import graal.systems.system.Project;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class ExperimentHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;
    private Project project;

    @BeforeEach
    public void before() {
        Mockito.reset(this.experimentManagerInputPort, this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        this.project = new Project();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.experimentManagerInputPort, this.tenantWebArgumentResolver, this.experimentManagerInputPort);
    }

    @Test
    @DisplayName("Update the name of a experiment by id, as JSON")
    public void updateNameOfExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");
        run.setName("old name 1");

        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setName("new name 1");

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":"new name 1",
                                "path":"/name"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "name":"new name 1"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }

    @Test
    @DisplayName("Replace the status of a experiment by id, as JSON")
    public void replaceStatusOfExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");

        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setStatus("new status 1");

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"add",
                                "value":"new status 1",
                                "path":"/status"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "status":"new status 1"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }

    @Test
    @DisplayName("Add the status of a experiment by id, as JSON")
    public void addStatusOfExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");
        run.setStatus("old status 1");

        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setStatus("new status 1");

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "from": null,
                                "value":"new status 1",
                                "path":"/status"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "status":"new status 1"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }


    @Test
    @DisplayName("Replace the end of a experiment by id, as JSON")
    public void replaceEndOfExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");

        Instant instant = Instant.ofEpochSecond(1706182137);
        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setEnd(instant);

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"add",
                                "value":1706182137,
                                "path":"/end"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "end":"2024-01-25T11:28:57Z"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }

    @Test
    @DisplayName("Add the end of a experiment by id, as JSON")
    public void addEndOfExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");
        run.setEnd(Instant.ofEpochSecond(1606182137));

        Instant instant = Instant.ofEpochSecond(1706182137);
        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setEnd(instant);

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":1706182137,
                                "path":"/end"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "end":"2024-01-25T11:28:57Z"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }

    @Test
    @DisplayName("Replace the end and status of a experiment by id, as JSON")
    public void replaceMultiExperimentRunById_json() {

        // Given
        Experiment experiment = new Experiment();
        experiment.setId("experiment1");
        experiment.setName("XXXXXXX");
        Metadata experimentMetadata = new Metadata();
        experimentMetadata.set("hint", "example");
        experiment.setMetadata(experimentMetadata);

        ExperimentRun run = new ExperimentRun();
        run.setId("experiment1");

        Instant instant = Instant.ofEpochSecond(1706182137);
        ExperimentRun newRun = new ExperimentRun();
        newRun.setId("experiment1");
        newRun.setEnd(instant);
        newRun.setStatus("RUNNING");

        when(this.projectManagerInputPort.findProjectById(this.tenant, "project1")).thenReturn(Mono.just(this.project));
        when(this.experimentManagerInputPort.findExperimentByRunId(this.tenant, this.project, "run1")).thenReturn(Mono.just(experiment));
        when(this.experimentManagerInputPort.findExperimentRunById(this.tenant, this.project, experiment, "run1")).thenReturn(Mono.just(run));
        when(this.experimentManagerInputPort.updateExperimentRun(this.tenant, this.project, run, newRun)).thenReturn(Mono.just(newRun));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/projects/project1/experiments/_/runs/run1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_EXPERIMENTRUN)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":1706182137.000000000,
                                "from":null,
                                "path":"/end"
                            },
                            {
                                "op":"replace",
                                "value":"RUNNING",
                                "from":null,
                                "path":"/status"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_EXPERIMENTRUN)
                .expectBody().json("""
                        {
                            "id":"experiment1",
                            "status":"RUNNING",
                            "end":"2024-01-25T11:28:57Z"
                        }
                        """);
        Mockito.verify(this.projectManagerInputPort).findProjectById(this.tenant, "project1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentByRunId(this.tenant, this.project, "run1");
        Mockito.verify(this.experimentManagerInputPort).findExperimentRunById(this.tenant, this.project, experiment, "run1");
        Mockito.verify(this.experimentManagerInputPort).updateExperimentRun(this.tenant, this.project, run, newRun);
    }

    private String getBase() {
        return Constants.V1;
    }
}
