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

import java.util.List;

/**
 * A {@code sas} job (ADR 0052): an inline program ({@code lines}), or a PROJECT — a zip archive
 * ({@code archive}) or a git repository ({@code repository}) — in which {@code program} designates the main
 * program; {@code lines} then runs before it (autoexec). {@code output} (s3://bucket/prefix) is
 * where the run publishes its outputs. Rules: {@link SasPrograms#check}.
 */
@Data
public class SASOptions extends Options {
    private List<String> lines;
    /** Main program in the project: relative path, without {@code ..}, ends with {@code .sas}. */
    private String program;
    /** Zip archive of the project (tenant library), extracted in the run. Excludes {@link #repository}. */
    private FileLibrary archive;
    /** Git repository of the project (https); the password is sealed on write. Excludes {@link #archive}. */
    private GitLibrary repository;
    /** {@code s3://<bucket>/<prefix>}: where to publish the outputs of the run. */
    private String output;
}
