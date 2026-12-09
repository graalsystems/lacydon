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
 * Un SQL Server « nu » (2019, 2022, Azure SQL), par {@code mssql-jdbc} — le pilote de Synapse, déjà
 * dans l'image. Ajouté le 2026-10-10 (lot L07, F1.1) : Synapse impose TLS vérifié, ce type suit
 * {@code ssl_mode}.
 */
@Data
public class SqlServerOptions extends ExternalDataWarehouseOptions {
}
