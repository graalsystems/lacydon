package graal.systems.system.sql;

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

import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.adapter.IcebergCatalogAccessAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * The SQL engines of warehouses (ADR 0020). Imported by {@code WorkloadsModule.SystemDomain}, under
 * the SAME flag as the domain that uses it ({@code graal.system.domain.enabled}): turned off, the
 * {@code DataWarehouseSqlAdapter} port receives the 501 stub of {@code DisabledModulePorts}.
 */
@Configuration(proxyBeanMethods = false)
@Import({JdbcDataWarehouseSqlAdapter.class, JdbcConnectionProbe.class})
public class SqlEngineConfig {

    /**
     * ADR 0135: the table procedures of the lake, on the tenant's Trino. Declared here, beside the SQL adapter it
     * uses; the maintenance queue only knows the port.
     */
    @Bean
    public TrinoTableMaintenance icebergMaintenanceEngine(ObjectProvider<JdbcDataWarehouseSqlAdapter> jdbc,
                                                          ObjectProvider<EngineWriterCredentialsAdapter> writers,
                                                          ObjectProvider<DataWarehouseManagerInputPort> warehouses,
                                                          ObjectProvider<IcebergCatalogAccessAdapter> catalog,
                                                          @Value("${keycloak.issuers:}") String issuerOrigin) {
        return new TrinoTableMaintenance(jdbc, writers, warehouses, catalog, issuerOrigin);
    }
}
