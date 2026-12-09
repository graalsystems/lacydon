package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import graal.systems.system.GitLibrary;

@JsonTypeName("dbt")
public abstract class DbtOptionsMixin {

    @JsonProperty("profile")
    private String profile;
    @JsonProperty("adapter")
    private String adapter;
    @JsonProperty("command")
    private String command;
    @JsonProperty("target")
    private String target;
    @JsonProperty("project_dir")
    private String projectDir;
    @JsonProperty("repository")
    private GitLibrary repository;

}
