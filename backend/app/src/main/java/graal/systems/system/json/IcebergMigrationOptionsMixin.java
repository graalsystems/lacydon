package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

import java.util.List;

/** Le type {@code iceberg-migration} (ADR 0105, lot H4). */
@JsonTypeName("iceberg-migration")
public abstract class IcebergMigrationOptionsMixin {

    @JsonProperty("metastore_connection_id")
    private String metastoreConnectionId;

    @JsonProperty("hdfs_connection_id")
    private String hdfsConnectionId;

    @JsonProperty("tables")
    private List<String> tables;

    @JsonProperty("action")
    private String action;

    @JsonProperty(value = "target_namespace", access = JsonProperty.Access.WRITE_ONLY)
    private String targetNamespace;

    @JsonProperty("allow_migrate")
    private Boolean allowMigrate;
}
