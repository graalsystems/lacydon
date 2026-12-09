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
 * Les moteurs SQL des entrepôts (ADR 0020). Importée par {@code WorkloadsModule.SystemDomain}, sous
 * le MÊME drapeau que le domaine qui s'en sert ({@code graal.system.domain.enabled}) : coupé, le port
 * {@code DataWarehouseSqlAdapter} reçoit le bouchon 501 de {@code DisabledModulePorts}.
 */
@Configuration(proxyBeanMethods = false)
@Import({JdbcDataWarehouseSqlAdapter.class, JdbcConnectionProbe.class})
public class SqlEngineConfig {
}
