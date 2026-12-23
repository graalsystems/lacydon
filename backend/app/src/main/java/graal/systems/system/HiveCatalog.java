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
 * The {@code hive} catalog of a DEDICATED Trino (ADR 0106, lot H2c): the Hive metastore of a project,
 * READ-ONLY, and
 * the {@code hdfs} connection of the same project where its files live (optional: without it, only the
 * metadata can be
 * read). Set when the engine is created, never changed afterwards; attaching it requires the permission to
 * write the
 * project.
 */
@Data
public class HiveCatalog {
    private String projectId;
    private String metastoreConnectionId;
    private String hdfsConnectionId;
}
