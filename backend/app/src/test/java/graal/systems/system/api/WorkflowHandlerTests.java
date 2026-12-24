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
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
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
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class WorkflowHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.workflowManagerInputPort, this.tenantWebArgumentResolver);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.workflowManagerInputPort, this.tenantWebArgumentResolver);
    }

    @Test
    @DisplayName("Find a workflow by an id, but not found")
    public void findById_notfound() {

        // Given
        when(this.workflowManagerInputPort.findWorkflowById(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/workflows/1")
                .accept(Constants.DATA_WORKFLOW)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"WORKFLOW_NOT_FOUND",
                            "message":"Workflow 1 doesn't exist"
                        }
                        """)
        ;
        Mockito.verify(this.workflowManagerInputPort).findWorkflowById(this.tenant, "1");
    }

    @Test
    @DisplayName("Delete a workflow by an id")
    public void deleteWorkflowByWorkflowId_json() {

        // Given
        when(this.workflowManagerInputPort.deleteWorkflowById(this.tenant, "1")).thenReturn(Mono.just(getWorkflow()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/workflows/1")
                .exchange();

        // Then
        actions
                .expectStatus().isAccepted();
        Mockito.verify(this.workflowManagerInputPort).deleteWorkflowById(this.tenant, "1");
    }

    @Test
    @DisplayName("Delete a workflow by an id, but not found")
    public void deleteWorkflowByWorkflowId_notFound() {

        // Given
        when(this.workflowManagerInputPort.deleteWorkflowById(this.tenant, "1")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .delete()
                .uri(getBase() + "/workflows/1")
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"WORKFLOW_NOT_FOUND",
                            "message":"Workflow 1 doesn't exist"
                        }
                        """);
        Mockito.verify(this.workflowManagerInputPort).deleteWorkflowById(this.tenant, "1");
    }

    @Test
    @DisplayName("Find a workflow by an id, as JSON")
    public void findById_json() {

        // Given
        when(this.workflowManagerInputPort.findWorkflowById(this.tenant, "1")).thenReturn(Mono.just(getWorkflow()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/workflows/1")
                .accept(Constants.DATA_WORKFLOW)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_WORKFLOW)
                .expectBody().json("""
                        {
                           "id":"123",
                           "name":"Test",
                           "metadata":{"key1":"value1"},
                           "created":"2018-08-02T13:25:54Z",
                           "updated":"2018-08-02T13:25:54Z"
                        }
                        """);
        Mockito.verify(this.workflowManagerInputPort).findWorkflowById(this.tenant, "1");
    }

    @Test
    @DisplayName("Find all workflows, as JSON")
    public void findAllWorkflows_json() {

        // Given
        when(this.workflowManagerInputPort.findWorkflows(this.tenant, PageRequest.of(0, 20))).thenReturn(Mono.just(new PageImpl<>(Arrays.asList(getWorkflow()), PageRequest.of(0, 20), 1)));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/workflows")
                .accept(Constants.DATA_WORKFLOW)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_WORKFLOW)
                .expectBody().json("""
                        {
                            "content": 
                                [
                                    {
                                        "name":"Test",
                                        "metadata":{"key1":"value1","subobject1":{"subkey1":"subvalue1"}},
                                        "created":"2018-08-02T13:25:54Z",
                                        "updated":"2018-08-02T13:25:54Z"
                                    }
                                ]
                        }
                        """);
        Mockito.verify(this.workflowManagerInputPort).findWorkflows(this.tenant, PageRequest.of(0, 20));
    }

    @Test
    @DisplayName("Find all runs for workflow, as JSON")
    public void findRunsByWorkflowId_json() {

        // Given
        when(this.workflowManagerInputPort.findRunsByWorkflowId(this.tenant, "1")).thenReturn(Flux.just(getRun()));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/workflows/1/runs")
                .accept(Constants.DATA_WORKFLOW_RUN)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_WORKFLOW_RUN)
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
        Mockito.verify(this.workflowManagerInputPort).findRunsByWorkflowId(this.tenant, "1");
    }

    private Workflow getWorkflow() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        Workflow workflow = new Workflow();
        workflow.setId("123");
        workflow.setCreated(now);
        workflow.setUpdated(now);
        workflow.setName("Test");
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        workflow.setMetadata(metadata);
        return workflow;
    }

    private WorkflowRun getRun() {
        long epochMilli = 1533216354000L;
        Instant now = Instant.ofEpochMilli(epochMilli);
        WorkflowRun workflowRun = new WorkflowRun();
        workflowRun.setId("123");
        workflowRun.setCreated(now);
        workflowRun.setUpdated(now);
        Metadata metadata = new Metadata();
        metadata.set("key1", "value1");
        metadata.set("subobject1", Collections.singletonMap("subkey1", "subvalue1"));
        workflowRun.setMetadata(metadata);
        return workflowRun;
    }

    private String getBase() {
        return Constants.V1;
    }
}
