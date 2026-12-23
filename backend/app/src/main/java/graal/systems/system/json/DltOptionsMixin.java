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
import graal.systems.system.GitLibrary;

import java.util.List;

/** The {@code dlt} type (ADR 0110): the contract names. */
@JsonTypeName("dlt")
public abstract class DltOptionsMixin {

    @JsonProperty("repository")
    private GitLibrary repository;

    @JsonProperty("project_dir")
    private String projectDir;

    @JsonProperty("python_path")
    private String pythonPath;

    @JsonProperty("module")
    private String module;

    @JsonProperty("parameters")
    private List<String> parameters;

    @JsonProperty("file")
    private String file;

    @JsonProperty("pipeline_name")
    private String pipelineName;
}
