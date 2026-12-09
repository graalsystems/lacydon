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

/** Le type {@code compare} (ADR 0105, lot H8). */
@JsonTypeName("compare")
public abstract class CompareOptionsMixin {

    @JsonProperty("left")
    private String left;

    @JsonProperty("right")
    private String right;

    @JsonProperty("keys")
    private List<String> keys;

    @JsonProperty("columns")
    private List<String> columns;

    @JsonProperty("tolerance")
    private Double tolerance;

    @JsonProperty("sample_rows")
    private Integer sampleRows;

    @JsonProperty("fail_on_difference")
    private Boolean failOnDifference;

    @JsonProperty("metastore_connection_id")
    private String metastoreConnectionId;

    @JsonProperty("hdfs_connection_id")
    private String hdfsConnectionId;
}
