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

import java.util.List;

/**
 * The {@code iceberg-migration} type (ADR 0105, lot H4): Hive tables of the customer's metastore
 * ({@code hive-metastore} connection, H2) converted into Iceberg tables of the tenant's {@code graal}
 * catalog, by a
 * platform Spark script ({@code spark} image).
 *
 * <ul>
 *   <li>{@code copy} (default): the data is REWRITTEN into graal's warehouse, partitions kept — what truly
 *       gets out of Hadoop;</li>
 *   <li>{@code snapshot}, {@code add_files}: Iceberg table that REFERENCES the files in place (customer
 *   HDFS);</li>
 *   <li>{@code migrate}: replaces the Hive table with an Iceberg table IN the customer's metastore — a write
 *   on their
 *       side, refused without {@code allow_migrate}.</li>
 * </ul>
 */
@Data
public class IcebergMigrationOptions extends Options {
    private String metastoreConnectionId;
    /** The {@code hdfs} connection where the table files live (egress, Kerberos ticket); optional. */
    private String hdfsConnectionId;
    /** Les tables, {@code base.table}. */
    private List<String> tables;
    /** {@code copy}, {@code snapshot}, {@code add_files} ou {@code migrate}. */
    private String action;
    /**
     * REMOVED on 2026-11-05: the target namespace is always that of the tenant ({@code t_<tenant>}), the only one
     * the Iceberg facade opens to it. Kept to REFUSE a value (400) instead of silently ignoring it; never returned.
     */
    private String targetNamespace;
    /** Required to be {@code true} for {@code migrate}. */
    private Boolean allowMigrate;
}
