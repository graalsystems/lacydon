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
 * Un job {@code sas} (ADR 0052) : un programme en ligne ({@code lines}), ou un PROJET — une archive zip
 * ({@code archive}) ou un dépôt git ({@code repository}) — dont {@code program} désigne le programme
 * principal ; {@code lines} s'exécute alors avant lui (autoexec). {@code output} (s3://bucket/préfixe) est
 * l'endroit où le run publie ses sorties. Règles : {@link SasPrograms#check}.
 */
@Data
public class SASOptions extends Options {
    private List<String> lines;
    /** Programme principal dans le projet : chemin relatif, sans {@code ..}, finit par {@code .sas}. */
    private String program;
    /** Archive zip du projet (bibliothèque du locataire), extraite dans le run. Exclut {@link #repository}. */
    private FileLibrary archive;
    /** Dépôt git du projet (https) ; le mot de passe est scellé à l'écriture. Exclut {@link #archive}. */
    private GitLibrary repository;
    /** {@code s3://<bucket>/<préfixe>} : où publier les sorties du run. */
    private String output;
}
