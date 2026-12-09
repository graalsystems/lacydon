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

/** Le type {@code hdfs-copy} (ADR 0105, lot H3). */
@JsonTypeName("hdfs-copy")
public abstract class HdfsCopyOptionsMixin {

    @JsonProperty("hdfs_connection_id")
    private String hdfsConnectionId;

    @JsonProperty("sources")
    private List<String> sources;

    @JsonProperty("target")
    private String target;

    @JsonProperty("overwrite")
    private Boolean overwrite;

    @JsonProperty("verify")
    private Boolean verify;

    @JsonProperty("max_maps")
    private Integer maxMaps;
}
