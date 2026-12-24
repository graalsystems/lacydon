package graal.systems.system;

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

import lombok.Data;

@Data
public class DbtOptions extends Options {
    private String adapter;
    private String command;
    private String profile = "/root/.dbt";
    private String target = "dev";
    /**
     * The project already present in the job IMAGE (absolute path), when a customer's image embeds it
     * ({@code docker_image}) instead of a library. Empty: the project comes from the library (2026-10-21).
     */
    private String projectDir;
    /**
     * ADR 0118: the dbt project pulled from a git repository (cloned by the platform into {@code
     * /workspace/repo}). When
     * present, {@code project_dir} and {@code profile} are RELATIVE to the repository; when absent, the previous
     * behavior
     * (library or customer image) stays the same.
     */
    private GitLibrary repository;
}
