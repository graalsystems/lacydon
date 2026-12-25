package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The tables of an add-on module: a PostgreSQL schema that belongs to it, and the master changelog that
 * populates it.
 *
 * @param schema    {@code s_<name>}, never a schema of the platform: a module does not alter its tables
 * @param changeLog under {@code classpath:/db/changelog/}, the only folder whose content makes the
 *                  fingerprint that decides whether Liquibase has anything to play
 */
public record ModuleMigration(String schema, String changeLog) {
}
