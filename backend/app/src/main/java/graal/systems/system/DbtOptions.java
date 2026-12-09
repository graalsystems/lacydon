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
     * Le projet déjà présent dans l'IMAGE du job (chemin absolu), quand l'image d'un client l'embarque
     * ({@code docker_image}) au lieu d'une bibliothèque. Vide : le projet vient de la bibliothèque (2026-10-21).
     */
    private String projectDir;
    /**
     * ADR 0118 : le projet dbt tiré d'un dépôt git (cloné par la plateforme dans {@code /workspace/repo}). Présent,
     * {@code project_dir} et {@code profile} sont RELATIFS au dépôt ; absent, le comportement d'avant (bibliothèque
     * ou image du client) reste le même.
     */
    private GitLibrary repository;
}
