package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

/**
 * A "bare" SQL Server (2019, 2022, Azure SQL), through {@code mssql-jdbc} — the Synapse driver, already
 * in the image. Added on 2026-10-10 (lot L07, F1.1): Synapse requires verified TLS, this type follows
 * {@code ssl_mode}.
 */
@Data
public class SqlServerOptions extends ExternalDataWarehouseOptions {
}
