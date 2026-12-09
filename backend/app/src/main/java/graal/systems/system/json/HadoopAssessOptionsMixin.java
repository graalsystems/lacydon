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

/** Le type {@code hadoop-assess} (ADR 0105, lot H6). */
@JsonTypeName("hadoop-assess")
public abstract class HadoopAssessOptionsMixin {

    @JsonProperty("resource_manager_connection_id")
    private String resourceManagerConnectionId;

    @JsonProperty("job_history_connection_id")
    private String jobHistoryConnectionId;

    @JsonProperty("oozie_connection_id")
    private String oozieConnectionId;

    @JsonProperty("ranger_connection_id")
    private String rangerConnectionId;

    @JsonProperty("hdfs_connection_id")
    private String hdfsConnectionId;

    @JsonProperty("hdfs_paths")
    private List<String> hdfsPaths;

    @JsonProperty("window_days")
    private Integer windowDays;

    @JsonProperty("max_applications")
    private Integer maxApplications;
}
