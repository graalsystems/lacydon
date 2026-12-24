package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** {@code hive_catalog} of a dedicated Trino (ADR 0106, lot H2c). */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public abstract class HiveCatalogMixin {
    @JsonProperty("project_id")
    private String projectId;
    @JsonProperty("metastore_connection_id")
    private String metastoreConnectionId;
    @JsonProperty("hdfs_connection_id")
    private String hdfsConnectionId;
}
