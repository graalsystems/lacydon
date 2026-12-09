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
 * Le type {@code dbmate} (ADR 0118) : les migrations SQL d'un DÉPÔT GIT, appliquées par {@code dbmate} dans l'image de
 * la plateforme ({@code graal.runtime.images.dbmate}) — aucune image de client. Règles : {@link DbmatePrograms#check}.
 *
 * <ul>
 *   <li>{@code repository} : le dépôt (même forme que celle d'un projet SAS ou d'un job dlt, {@link GitRepositories}) —
 *       cloné par l'init-container {@code git-clone} de la plateforme, seul porteur du mot de passe git ;</li>
 *   <li>{@code migrationsDir} : le dossier des migrations DANS le dépôt (défaut {@value #DEFAULT_MIGRATIONS_DIR}) ;</li>
 *   <li>{@code command} : {@code up} (défaut), {@code migrate} (son synonyme), {@code status} ou {@code rollback} —
 *       jamais {@code drop} ni {@code create} : ce type ne détruit ni ne crée de base ;</li>
 *   <li>{@code noDumpSchema} : vrai par défaut — dbmate n'écrit pas {@code schema.sql} (le dépôt est en lecture
 *       seule, l'image n'a pas {@code pg_dump}) ;</li>
 *   <li>{@code after} : un script Python du dépôt (relatif à sa racine) lancé APRÈS des migrations réussies, avec
 *       {@code pythonPath} dans le {@code PYTHONPATH} ; il lit {@code DATABASE_URL} et les secrets du job dans son
 *       environnement.</li>
 * </ul>
 * La base visée est celle de la liaison {@code destination} ({@code connection_bindings}, ADR 0109) : sa variable
 * {@code <prefixe>_URL} devient {@code DATABASE_URL}. Sans liaison, un secret ou une variable {@code DATABASE_URL}.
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
