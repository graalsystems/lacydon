package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Project;
import graal.systems.system.TrinoOptions;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR 0133: a data connection to the tenant's engine reads as whoever explores it, so the decisions are theirs. */
class DataConnectionReaderTest {

    @Test
    @DisplayName("the query of a connection to a dedicated engine carries the caller, not an identity of the platform")
    @SuppressWarnings("unchecked")
    void theReaderIsTheCaller() {
        Tenant tenant = new Tenant();
        tenant.setId("t-1");
        Project project = new Project();
        project.setId("p-1");
        DataConnection connection = new DataConnection();
        connection.setId("c-1");
        connection.setType(DataConnection.TRINO);
        connection.setDataWarehouseId("dw-1");
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setId("dw-1");
        warehouse.setType("managed");
        warehouse.setInfrastructureId("infra");
        TrinoOptions options = new TrinoOptions();
        options.setHost("trino.test");
        warehouse.setOptions(options);

        DataConnectionRepositoryAdapter repository = mock(DataConnectionRepositoryAdapter.class);
        when(repository.findConnectionById(tenant, "p-1", "c-1")).thenReturn(Mono.just(connection));
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        DataWarehouseRepositoryAdapter warehouses = mock(DataWarehouseRepositoryAdapter.class);
        when(warehouses.findDataWarehouseById(tenant, "dw-1")).thenReturn(Mono.just(warehouse));
        List<Authentication> readAs = new ArrayList<>();
        DataWarehouseManagerInputPort engine = mock(DataWarehouseManagerInputPort.class);
        when(engine.queryDataWarehouse(any(), any(), any())).thenAnswer(inv -> ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication).doOnNext(readAs::add).then(Mono.empty()));
        ObjectProvider<DataWarehouseManagerInputPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(engine);
        DataConnectionManager manager = new DataConnectionManager(repository, List.of(), null, null, rbac, null);
        manager.setManagedResources(warehouses, null, provider, null);

        manager.testConnection(tenant, project, "c-1", null)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("reader", null)))
                .block(Duration.ofSeconds(5));

        assertThat(readAs).extracting(Authentication::getName).containsExactly("reader");
    }
}
