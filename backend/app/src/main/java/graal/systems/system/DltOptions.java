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
 * Le type {@code dlt} (ADR 0110) : le code d'un pipeline dlt tiré d'un DÉPÔT GIT, lancé dans l'image dlt de la
 * plateforme ({@code graal.runtime.images.dlt}) — aucune image de client. Règles : {@link DltPrograms#check}.
 *
 * <ul>
 *   <li>{@code repository} : le dépôt (même forme que celle d'un projet SAS, {@link GitRepositories}) — cloné par
 *       l'init-container {@code git-clone} de la plateforme, seul porteur du mot de passe (scellé à l'écriture) ;</li>
 *   <li>{@code projectDir} : le répertoire de travail DANS le dépôt (là où dlt lit {@code .dlt/}) ;</li>
 *   <li>{@code pythonPath} : le dossier du dépôt ajouté au {@code PYTHONPATH} (ex. {@code extract/src}) ;</li>
 *   <li>{@code module} ({@code python -m}) OU {@code file} ({@code python <fichier>}, relatif à {@code projectDir}),
 *       avec ses {@code parameters} ;</li>
 *   <li>{@code pipelineName} : facultatif ; s'il est posé, seuls les pipelines de ce nom comptent dans les résultats,
 *       le rapport et le lignage du run.</li>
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
