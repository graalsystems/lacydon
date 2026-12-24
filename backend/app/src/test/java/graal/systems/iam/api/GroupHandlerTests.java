package graal.systems.iam.api;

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

import graal.systems.core.Group;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.iam.ApiConfiguration;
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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.when;

// S1: in Boot 4, the WebTestClient bean no longer comes from an implicit ContextCustomizer;
// WebTestClientAutoConfiguration must be imported through @AutoConfigureWebTestClient.
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class GroupHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.groupManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.groupManagerInputPort);
    }

    @Test
    @DisplayName("Update a group by id, as JSON")
    public void updateGroupById_json() {

        // Given
        Group group = new Group();
        group.setId("group1");
        group.setName("XXXXXXX");
        Metadata groupMetadata = new Metadata();
        groupMetadata.set("hint", "example");
        group.setMetadata(groupMetadata);

        Group newGroup = new Group();
        newGroup.setId("group1");
        newGroup.setName("new name 1");
        Metadata newGroupMetadata = new Metadata();
        newGroupMetadata.set("hint", "example");
        newGroup.setMetadata(newGroupMetadata);

        when(this.groupManagerInputPort.findGroupById(this.tenant, "group1")).thenReturn(Mono.just(group));
        when(this.groupManagerInputPort.updateGroup(this.tenant, group, newGroup)).thenReturn(Mono.just(newGroup));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/groups/group1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_GROUP)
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
                .expectHeader().contentType(Constants.DATA_GROUP)
                .expectBody().json("""
                        {
                            "created":null,
                            "description":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"group1",
                            "name":"new name 1",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.groupManagerInputPort).findGroupById(this.tenant, "group1");
        Mockito.verify(this.groupManagerInputPort).updateGroup(this.tenant, group, newGroup);
    }

    @Test
    @DisplayName("Find an group by id, as JSON")
    public void findGroupById_json() {

        // Given
        Group group = new Group();
        group.setId("group1");
        group.setName("legroupname");
        Metadata metadata = new Metadata();
        metadata.set("hint", "example");
        group.setMetadata(metadata);

        when(this.groupManagerInputPort.findGroupById(this.tenant, "group1")).thenReturn(Mono.just(group));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/groups/group1")
                .accept(Constants.DATA_GROUP)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_GROUP)
                .expectBody().json("""
                        {
                            "created":null,
                            "metadata": {
                                "hint":"example"
                            },
                            "id":"group1",
                            "name":"legroupname",
                            "updated":null
                        }
                        """);
        Mockito.verify(this.groupManagerInputPort).findGroupById(this.tenant, "group1");
    }

    @Test
    @DisplayName("Find an group by id but not found, as JSON")
    public void findGroupByIdNotFound_json() {

        // Given
        when(this.groupManagerInputPort.findGroupById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/groups/unknown")
                .accept(Constants.DATA_GROUP)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                        {
                            "code":"GROUP_NOT_FOUND",
                            "message":"Group unknown doesn't exist"
                        }
                        """);
        Mockito.verify(this.groupManagerInputPort).findGroupById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Find all groups, as JSON")
    public void findGroups_json() {

        // Given
        Group group = new Group();
        group.setId("group1");
        group.setName("legroupname");
        Metadata metadata = new Metadata();
        metadata.set("hint", "example");
        group.setMetadata(metadata);
        when(this.groupManagerInputPort.findGroups(this.tenant)).thenReturn(Flux.just(group));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/groups")
                .accept(Constants.DATA_GROUP)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_GROUP)
                .expectBody().json("""
                        [
                            {
                                "created":null,
                                "metadata": {
                                    "hint":"example"
                                },
                                "id":"group1",
                                "name":"legroupname",
                                "updated":null
                            }
                        ]
                        """);
        Mockito.verify(this.groupManagerInputPort).findGroups(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}
