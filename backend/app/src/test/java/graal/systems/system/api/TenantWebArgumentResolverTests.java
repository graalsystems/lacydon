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

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.rest.TenantUtils;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
public class TenantWebArgumentResolverTests {

    @Mock
    private TenantManagerInputPort tenantManagerInputPort;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantManagerInputPort);
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.tenantManagerInputPort);
    }

    @Test
    @DisplayName("With missing header")
    public void notHeader() {

        // Given
        TenantWebArgumentResolver tenantWebArgumentResolver = new TenantWebArgumentResolver(this.tenantManagerInputPort);
        MockServerRequest request = MockServerRequest.builder()
                .build();

        // When
        Assertions.assertThrows(InternalException.class, () -> {
            tenantWebArgumentResolver.getTenant(request);
        });

        // Then

    }

    @Test
    @DisplayName("With unknown tenant")
    public void unknownTenant() {

        // Given
        TenantWebArgumentResolver tenantWebArgumentResolver = new TenantWebArgumentResolver(this.tenantManagerInputPort);
        MockServerRequest request = MockServerRequest.builder()
                .header(TenantUtils.X_TENANT_ID, "Unkown?")
                .build();
        Mockito.when(this.tenantManagerInputPort.findTenantById("Unkown?")).thenReturn(Mono.empty());

        // When
        Mono<Tenant> result = tenantWebArgumentResolver.getTenant(request);

        // Then
        StepVerifier
                .create(result)
                .expectError(InternalException.class)
                .verify();
        Mockito.verify(this.tenantManagerInputPort).findTenantById(Mockito.any());
    }


    @Test
    @DisplayName("With found tenant")
    public void ok() {

        // Given
        TenantWebArgumentResolver tenantWebArgumentResolver = new TenantWebArgumentResolver(this.tenantManagerInputPort);
        MockServerRequest request = MockServerRequest.builder()
                .header(TenantUtils.X_TENANT_ID, "tenant1")
                .build();
        Tenant tenant = new Tenant();
        tenant.setId("tenant1");
        Mockito.when(this.tenantManagerInputPort.findTenantById("tenant1")).thenReturn(Mono.just(tenant));

        // When
        Mono<Tenant> result = tenantWebArgumentResolver.getTenant(request);

        // Then
        StepVerifier
                .create(result)
                .expectNext(tenant)
                .expectComplete()
                .verify();
        Mockito.verify(this.tenantManagerInputPort).findTenantById("tenant1");
    }
}
