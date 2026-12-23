package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;

import static org.mockito.Mockito.mock;

/**
 * Security review of 2026-09-29, item 3 (option a): {@code POST /api/v1/devices} remains public —
 * the enrollment signature is the real check — but its body is bounded. The REAL chain
 * {@link GraalSecurityConfig} and the real {@link DeviceRegistrationBodyLimit}, limit lowered to
 * 1 KiB for the test; the handler reads the whole body, like {@code DeviceHandler#createDevice}.
 */
class DeviceRegistrationBodyLimitTest {

    private static final int LIMIT = 1024;

    private AnnotationConfigApplicationContext context;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        this.context = new AnnotationConfigApplicationContext(Chain.class);
        this.client = WebTestClient.bindToApplicationContext(this.context).build();
    }

    @AfterEach
    void tearDown() {
        this.context.close();
    }

    @Test
    @DisplayName("POST /api/v1/devices without a token, body under the limit: reaches the handler (public route)")
    void anonymousRegistrationUnderTheLimitReachesTheHandler() {
        this.client.post().uri("/api/v1/devices").bodyValue(new byte[LIMIT])
                .exchange()
                .expectStatus().isCreated();
    }

    @Test
    @DisplayName("Content-Length beyond the limit: 413, the handler is not called")
    void anAnnouncedOversizedBodyIs413() {
        this.client.post().uri("/api/v1/devices").bodyValue(new byte[LIMIT + 1])
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    @DisplayName("body without Content-Length (chunked) beyond the limit: 413")
    void aChunkedOversizedBodyIs413() {
        Flux<DataBuffer> chunks = Flux.range(0, 4)
                .map(i -> DefaultDataBufferFactory.sharedInstance.wrap(new byte[LIMIT / 2]));
        this.client.post().uri("/api/v1/devices").body(chunks, DataBuffer.class)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    @Test
    @DisplayName("the limit only applies to POST /api/v1/devices")
    void otherRoutesAreNotBounded() {
        this.client.post().uri("/api/v1/tickets").bodyValue(new byte[LIMIT * 4])
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.ACCEPTED);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    @Import(GraalSecurityConfig.class)
    static class Chain {

        @Bean
        DeviceRegistrationBodyLimit deviceRegistrationBodyLimit() {
            return new DeviceRegistrationBodyLimit(LIMIT);
        }

        @Bean
        TenantManagerInputPort tenantManagerInputPort() {
            return mock(TenantManagerInputPort.class);
        }

        @Bean
        UserRepositoryAdapter userRepositoryAdapter() {
            return mock(UserRepositoryAdapter.class);
        }

        @Bean
        RouterFunction<ServerResponse> routes() {
            return RouterFunctions.route()
                    .POST("/api/v1/devices", r -> r.bodyToMono(byte[].class)
                            .then(ServerResponse.status(HttpStatus.CREATED).build()))
                    .POST("/api/v1/tickets", r -> r.bodyToMono(byte[].class)
                            .then(ServerResponse.status(HttpStatus.ACCEPTED).build()))
                    .build();
        }
    }
}
