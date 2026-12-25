package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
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

/** A data connection to the tenant's engine: who it reads as (ADR 0133), and what its test says when the engine is stopped. */
class DataConnectionReaderTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private final DataWarehouseManagerInputPort engine = mock(DataWarehouseManagerInputPort.class);

    @Test
    @DisplayName("the query of a connection to a dedicated engine carries the caller, not an identity of the platform")
    void theReaderIsTheCaller() {
        List<Authentication> readAs = new ArrayList<>();
        when(this.engine.queryDataWarehouse(any(), any(), any())).thenAnswer(inv -> ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication).doOnNext(readAs::add).then(Mono.empty()));

        manager().testConnection(this.tenant, this.project, "c-1", null)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("reader", null)))
                .block(Duration.ofSeconds(5));

        assertThat(readAs).extracting(Authentication::getName).containsExactly("reader");
    }

    @Test
    @DisplayName("the test of a connection to a stopped warehouse answers \"not connected\" and says to start it")
    void aStoppedWarehouseIsNotAFailureOfTheTest() {
        when(this.engine.queryDataWarehouse(any(), any(), any()))
                .thenReturn(Mono.error(new ConflictException(StandardErrorCodes.DATAWAREHOUSE_STOPPED.getError("dw-1"))));

        ConnectionTestResult result = manager().testConnection(this.tenant, this.project, "c-1", null).block(Duration.ofSeconds(5));

        assertThat(result.isOk()).isFalse();
        assertThat(result.getMessage()).isEqualTo("the data warehouse is stopped: start it, then test again");
    }

    @SuppressWarnings("unchecked")
    private DataConnectionManager manager() {
        this.tenant.setId("t-1");
        this.project.setId("p-1");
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
        when(repository.findConnectionById(this.tenant, "p-1", "c-1")).thenReturn(Mono.just(connection));
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        when(rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class))).thenAnswer(inv -> inv.getArgument(4));
        DataWarehouseRepositoryAdapter warehouses = mock(DataWarehouseRepositoryAdapter.class);
        when(warehouses.findDataWarehouseById(this.tenant, "dw-1")).thenReturn(Mono.just(warehouse));
        ObjectProvider<DataWarehouseManagerInputPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.engine);
        DataConnectionManager manager = new DataConnectionManager(repository, List.of(), null, null, rbac, null);
        manager.setManagedResources(warehouses, null, provider, null);
        return manager;
    }
}
