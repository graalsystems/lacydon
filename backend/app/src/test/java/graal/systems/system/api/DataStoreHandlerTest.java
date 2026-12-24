package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.rest.RefusalStatus;
import graal.systems.system.DataStore;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.json.CoreJacksonConfigurer;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataStorePolicyInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Security review of 2026-11-14 (finding 10): the permission BEFORE validation. A reader's PATCH applied the JSON
 * Patch (and returned its 400) before the manager checked {@code /datastore/edit}; the POST read the body
 * before {@code /datastore/create}. From now on: 403, and the body is not even read.
 */
class DataStoreHandlerTest {

    private DataStoreManagerInputPort manager;
    private DataStoreHandler handler;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void before() {
        this.manager = Mockito.mock(DataStoreManagerInputPort.class);
        TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
        this.tenant.setId("energie-demo");
        Mockito.when(tenants.getTenant(any())).thenReturn(Mono.just(this.tenant));
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        ObjectMapper mapper = builder.build();
        this.handler = new DataStoreHandler(this.manager, Mockito.mock(DataStorePolicyInputPort.class), tenants, mapper,
                Mockito.mock(ManagedConnectionLinks.class));
    }

    private static void forbidden(Throwable e, MockServerRequest request) {
        assertThat(e).isInstanceOf(InternalException.class);
        assertThat(((InternalException) e).getError().getCode()).isEqualTo("UNAUTHORIZED");
        assertThat(RefusalStatus.of((InternalException) e, request)).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("a reader gets 403, not 400, on an invalid PATCH: the patch is neither read nor applied")
    void aReaderGets403NotAValidationError() {
        DataStore current = new DataStore();
        current.setId("ds-1");
        current.setName("vectors");
        current.setEngine("qdrant");
        Mockito.when(this.manager.findDataStoreById(this.tenant, "ds-1")).thenReturn(Mono.just(current));
        Mockito.when(this.manager.requireDataStoreEdit(this.tenant, "ds-1"))
                .thenReturn(Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/datastore/edit")));
        AtomicBoolean read = new AtomicBoolean();
        JsonNode invalid = JsonMapper.builder().build().readTree("[{\"op\":\"replace\",\"path\":\"/name\",\"value\":[1]}]");
        MockServerRequest request = MockServerRequest.builder()
                .pathVariable("datastore_id", "ds-1").header(HttpHeaders.AUTHORIZATION, "Bearer reader")
                .body(Mono.just(invalid).doOnSubscribe(s -> read.set(true)));

        StepVerifier.create(this.handler.updateDataStore(request)).verifyErrorSatisfies(e -> forbidden(e, request));
        assertThat(read).as("the body is not read before the permission").isFalse();
        Mockito.verify(this.manager, Mockito.never()).updateDataStore(any(), any(), any());
    }

    @Test
    @DisplayName("POST without /datastore/create: 403 before the body is read (even unreadable)")
    void creationRightBeforeTheBody() {
        Mockito.when(this.manager.requireDataStoreCreate(this.tenant))
                .thenReturn(Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/datastore/create")));
        AtomicBoolean read = new AtomicBoolean();
        MockServerRequest request = MockServerRequest.builder().header(HttpHeaders.AUTHORIZATION, "Bearer reader")
                .body(Mono.<DataStore>error(new IllegalStateException("unreadable body")).doOnSubscribe(s -> read.set(true)));

        StepVerifier.create(this.handler.createDataStore(request)).verifyErrorSatisfies(e -> forbidden(e, request));
        assertThat(read).isFalse();
        Mockito.verify(this.manager, Mockito.never()).createDataStore(any(), any());
    }

    @Test
    @DisplayName("with the permission: the PATCH is applied then handed to the handler")
    void anEditorPatches() {
        DataStore current = new DataStore();
        current.setId("ds-1");
        current.setName("vectors");
        current.setEngine("qdrant");
        Mockito.when(this.manager.findDataStoreById(this.tenant, "ds-1")).thenReturn(Mono.just(current));
        Mockito.when(this.manager.requireDataStoreEdit(this.tenant, "ds-1")).thenReturn(Mono.empty());
        Mockito.when(this.manager.updateDataStore(eq(this.tenant), eq(current), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));
        ManagedConnectionLinks links = Mockito.mock(ManagedConnectionLinks.class);
        Mockito.when(links.ensure(any(), any(DataStore.class))).thenAnswer(i -> Mono.just(i.getArgument(1)));
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        DataStoreHandler withLinks = new DataStoreHandler(this.manager, Mockito.mock(DataStorePolicyInputPort.class),
                tenantsOf(this.tenant), builder.build(), links);
        JsonNode patch = JsonMapper.builder().build().readTree("[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"renamed\"}]");
        MockServerRequest request = MockServerRequest.builder().pathVariable("datastore_id", "ds-1").body(Mono.just(patch));

        StepVerifier.create(withLinks.updateDataStore(request))
                .assertNext(r -> assertThat(r.statusCode()).isEqualTo(HttpStatus.OK))
                .verifyComplete();
        Mockito.verify(this.manager).updateDataStore(eq(this.tenant), eq(current), Mockito.argThat(d -> "renamed".equals(d.getName())));
    }

    private static TenantWebArgumentResolver tenantsOf(Tenant tenant) {
        TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
        Mockito.when(tenants.getTenant(any())).thenReturn(Mono.just(tenant));
        return tenants;
    }
}
