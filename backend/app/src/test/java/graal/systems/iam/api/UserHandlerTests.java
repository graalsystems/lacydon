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

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.User;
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
public class UserHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.userManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.userManagerInputPort);
    }

    @Test
    @DisplayName("Update a user by id, as JSON")
    public void updateUserById_json() {

        // Given
        User user = new User();
        user.setId("user1");
        user.setUsername("XXXXXXX");
        Metadata userMetadata = new Metadata();
        userMetadata.set("hint", "example");
        user.setMetadata(userMetadata);

        User newUser = new User();
        newUser.setId("user1");
        newUser.setUsername("new name 1");
        Metadata newUserMetadata = new Metadata();
        newUserMetadata.set("hint", "example");
        newUser.setMetadata(newUserMetadata);

        when(this.userManagerInputPort.findUserById(this.tenant, "user1")).thenReturn(Mono.just(user));
        when(this.userManagerInputPort.updateUser(this.tenant, user, newUser)).thenReturn(Mono.just(newUser));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .patch()
                .uri(getBase() + "/users/user1")
                .contentType(Constants.DATA_PATCH)
                .accept(Constants.DATA_USER)
                .bodyValue("""
                        [
                            {
                                "op":"replace",
                                "value":"new name 1",
                                "path":"/username"
                            }
                        ]
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_USER)
                .expectBody().json("""
                {
                    "created":null,
                    "metadata": {
                        "hint":"example"
                    },
                    "id":"user1",
                    "username":"new name 1",
                    "updated":null
                }
                """);
        Mockito.verify(this.userManagerInputPort).findUserById(this.tenant, "user1");
        Mockito.verify(this.userManagerInputPort).updateUser(this.tenant, user, newUser);
    }
    
    @Test
    @DisplayName("Find an user by id, as JSON")
    public void findUserById_json() {

        // Given
        User user = new User();
        user.setId("user1");
        user.setUsername("leusername");
        user.setFirstname("eeeee");
        user.setLastname("XXXXXXX");
        user.setPassword("secret");
        user.setEmail("lemail");
        Metadata metadata = new Metadata();
        metadata.set("hint", "example");
        user.setMetadata(metadata);

        when(this.userManagerInputPort.findUserById(this.tenant, "user1")).thenReturn(Mono.just(user));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/users/user1")
                .accept(Constants.DATA_USER)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_USER)
                .expectBody().json("""
                {
                    "created":null,
                    "metadata": {
                        "hint":"example"
                    },
                    "id":"user1",
                    "firstname":"eeeee",
                    "lastname":"XXXXXXX",
                    "username":"leusername",
                    "email":"lemail",
                    "updated":null
                }
                """);
        Mockito.verify(this.userManagerInputPort).findUserById(this.tenant, "user1");
    }

    @Test
    @DisplayName("Find an user by id but not found, as JSON")
    public void findUserByIdNotFound_json() {

        // Given
        when(this.userManagerInputPort.findUserById(this.tenant, "unknown")).thenReturn(Mono.empty());

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/users/unknown")
                .accept(Constants.DATA_USER)
                .exchange();

        // Then
        actions
                .expectStatus().isNotFound()
                .expectHeader().contentType(Constants.DATA_ERROR)
                .expectBody().json("""
                {
                    "code":"USER_NOT_FOUND",
                    "message":"User unknown doesn't exist"
                }
                """);
        Mockito.verify(this.userManagerInputPort).findUserById(this.tenant, "unknown");
    }

    @Test
    @DisplayName("Find all users, as JSON")
    public void findUsers_json() {

        // Given
        User user = new User();
        user.setId("user1");
        user.setUsername("leusername");
        user.setFirstname("eeeee");
        user.setLastname("XXXXXXX");
        user.setPassword("secret");
        user.setEmail("lemail");
        Metadata metadata = new Metadata();
        metadata.set("hint", "example");
        user.setMetadata(metadata);
        when(this.userManagerInputPort.findUsers(this.tenant)).thenReturn(Flux.just(user));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/users")
                .accept(Constants.DATA_USER)
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(Constants.DATA_USER)
                .expectBody().json("""
                [
                    {
                        "created":null,
                        "metadata": {
                            "hint":"example"
                        },
                        "id":"user1",
                        "firstname":"eeeee",
                        "lastname":"XXXXXXX",
                        "username":"leusername",
                        "email":"lemail",
                        "updated":null
                    }
                ]
                """);
        Mockito.verify(this.userManagerInputPort).findUsers(this.tenant);
    }

    private String getBase() {
        return Constants.V1;
    }
}
