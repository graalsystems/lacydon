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
}
