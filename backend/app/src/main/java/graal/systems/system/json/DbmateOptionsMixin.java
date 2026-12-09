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

/** Le type {@code dbmate} (ADR 0118) : les noms du contrat. */
@JsonTypeName("dbmate")
public abstract class DbmateOptionsMixin {

    @JsonProperty("repository")
    private GitLibrary repository;

    @JsonProperty("migrations_dir")
    private String migrationsDir;

    @JsonProperty("command")
    private String command;

    @JsonProperty("no_dump_schema")
    private Boolean noDumpSchema;

    @JsonProperty("after")
    private String after;

    @JsonProperty("python_path")
    private String pythonPath;
}
