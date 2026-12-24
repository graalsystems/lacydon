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

/**
 * The {@code dbmate} type (ADR 0118): the SQL migrations of a GIT REPOSITORY, applied by {@code dbmate} in the
 * platform image ({@code graal.runtime.images.dbmate}) — no customer image. Rules: {@link DbmatePrograms#check}.
 *
 * <ul>
 *   <li>{@code repository}: the repository (same shape as that of a SAS project or a dlt job, {@link
 *   GitRepositories}) —
 *       cloned by the platform's {@code git-clone} init container, the only holder of the git password;</li>
 *   <li>{@code migrationsDir}: the migrations folder IN the repository (default {@value
 *   #DEFAULT_MIGRATIONS_DIR});</li>
 *   <li>{@code command}: {@code up} (default), {@code migrate} (its synonym), {@code status} or {@code
 *   rollback} —
 *       never {@code drop} or {@code create}: this type neither destroys nor creates a database;</li>
 *   <li>{@code noDumpSchema}: true by default — dbmate does not write {@code schema.sql} (the repository is
 *       read-only, the image has no {@code pg_dump});</li>
 *   <li>{@code after}: a Python script of the repository (relative to its root) run AFTER successful
 *   migrations, with
 *       {@code pythonPath} in the {@code PYTHONPATH}; it reads {@code DATABASE_URL} and the job secrets from its
 *       environment.</li>
 * </ul>
 * The target database is that of the {@code destination} binding ({@code connection_bindings}, ADR 0109): its
 * variable
 * {@code <prefix>_URL} becomes {@code DATABASE_URL}. Without a binding, a {@code DATABASE_URL} secret or
 * variable.
 */
@Data
public class DbmateOptions extends Options {
    public static final String DEFAULT_MIGRATIONS_DIR = "db/migrations";

    private GitLibrary repository;
    private String migrationsDir;
    private String command;
    private Boolean noDumpSchema;
    private String after;
    private String pythonPath;
}
