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
import lombok.EqualsAndHashCode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Un job NOTEBOOK (F3.4, ADR 0042 §4) : un {@code .ipynb} exécuté de bout en bout par {@code nbclient},
 * comme papermill (cellule taguée {@code parameters}, valeurs injectées juste après), dans l'image
 * {@code jupyter} de la plateforme. Le notebook exécuté (et sa version HTML) est la SORTIE du run :
 * rangé comme artefacts d'un run MLflow du projet quand le suivi est disponible, résumé dans
 * {@code run.metadata.results} dans tous les cas.
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class NotebookOptions extends Options {

    /** Plafond du notebook INLINE ({@link #source}) : il voyage dans la ConfigMap du run (≤ 1 Mio). */
    public static final int MAX_SOURCE_BYTES = 512 * 1024;

    /** Le notebook déposé dans {@code /workspace} (bibliothèque du job), chemin relatif. */
    private String notebook;
    /** OU le notebook lui-même (JSON nbformat 4), pour un notebook court. */
    private String source;
    /** Les valeurs injectées après la cellule taguée {@code parameters} (sinon en tête). */
    private Map<String, Object> parameters = new LinkedHashMap<>();
    /** Le noyau (défaut {@code python3}). */
    private String kernel;
    /** Délai d'une cellule, en secondes (défaut 600). */
    private Integer cellTimeoutSeconds;
    /** L'expérience MLflow du projet où ranger les sorties (défaut {@code notebooks}). */
    private String experiment;
}
