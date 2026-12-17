package graal.systems.system.storage.job.jdbc;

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

import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.FetchSpec;
import org.springframework.r2dbc.core.Parameter;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * La majeure d'un entrepôt change à la bascule d'une montée (ADR 0100, addendum) : la mise à jour de la ligne doit
 * l'écrire. Avant 2026-12-17 l'UPDATE l'oubliait, et l'API annonçait encore l'ancienne majeure d'un serveur monté.
 * Sans base : la requête et ses paramètres sont lus sur un DatabaseClient simulé.
 */
class DataWarehouseVersionUpdateTest {

    @Test
    @DisplayName("updateDataWarehouse écrit la version (gardée telle quelle quand l'objet n'en porte pas)")
    @SuppressWarnings("unchecked")
    void theUpdateWritesTheVersion() {
        DatabaseClient client = Mockito.mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec = Mockito.mock(DatabaseClient.GenericExecuteSpec.class, Mockito.RETURNS_SELF);
        FetchSpec<Map<String, Object>> fetch = Mockito.mock(FetchSpec.class);
        Mockito.when(client.sql(anyString())).thenReturn(spec);
        Mockito.when(spec.fetch()).thenReturn(fetch);
        Mockito.when(fetch.rowsUpdated()).thenReturn(Mono.just(1L));
        R2dbcDataWarehouseRepositoryAdapterImpl repository = new R2dbcDataWarehouseRepositoryAdapterImpl(client, JsonMapper.builder().build());

        Tenant tenant = new Tenant();
        tenant.setId("t-1");
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dw-1");
        dataWarehouse.setName("entrepot");
        dataWarehouse.setVersion("18");
        dataWarehouse.setUpdated(Instant.parse("2026-12-17T13:55:02Z"));

        StepVerifier.create(repository.updateDataWarehouse(tenant, dataWarehouse)).expectNextCount(1).verifyComplete();

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        Mockito.verify(client).sql(sql.capture());
        assertThat(sql.getValue()).contains("version = coalesce(:version, version)");
        Mockito.verify(spec).bind(eq("version"), eq(Parameter.fromOrEmpty("18", String.class)));

        Mockito.clearInvocations(spec);
        dataWarehouse.setVersion(null);
        StepVerifier.create(repository.updateDataWarehouse(tenant, dataWarehouse)).expectNextCount(1).verifyComplete();
        Mockito.verify(spec).bind(eq("version"), eq(Parameter.empty(String.class)));
        Mockito.verify(spec, Mockito.never()).bind(eq("version"), (Object) any(String.class));
    }
}
