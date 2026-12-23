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

import java.util.List;

/**
 * The {@code dlt} type (ADR 0110): the code of a dlt pipeline pulled from a GIT REPOSITORY, run in the
 * platform's dlt
 * image ({@code graal.runtime.images.dlt}) — no customer image. Rules: {@link DltPrograms#check}.
 *
 * <ul>
 *   <li>{@code repository}: the repository (same shape as that of a SAS project, {@link GitRepositories}) —
 *   cloned by
 *       the platform's {@code git-clone} init container, the only holder of the password (sealed on write);</li>
 *   <li>{@code projectDir}: the working directory IN the repository (where dlt reads {@code .dlt/});</li>
 *   <li>{@code pythonPath}: the repository folder added to the {@code PYTHONPATH} (e.g. {@code
 *   extract/src});</li>
 *   <li>{@code module} ({@code python -m}) OR {@code file} ({@code python <file>}, relative to {@code
 *   projectDir}),
 *       with its {@code parameters};</li>
 *   <li>{@code pipelineName}: optional; if set, only the pipelines with this name count in the results,
 *       the report and the lineage of the run.</li>
 * </ul>
 */
@Data
public class DltOptions extends Options {
    private GitLibrary repository;
    private String projectDir;
    private String pythonPath;
    private String module;
    private List<String> parameters;
    private String file;
    private String pipelineName;
}
