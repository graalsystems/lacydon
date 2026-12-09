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

/**
 * Les options d'un job de CONSTRUCTION d'image de runtime (type {@code runtime}). Ce chemin est
 * <strong>coupé</strong> en v1 (dette 53 de {@code backend/CLAUDE.md}, soldée le 2026-10-03) : il
 * faisait tourner dans {@code graal-run} un init-container {@code ubuntu:xenial} et l'exécuteur
 * {@code gcr.io/kaniko-project/executor:debug}, deux images hors du registre de la plateforme,
 * avec les identifiants du registre du locataire en ligne de commande. La classe reste pour lire
 * le contrat et les jobs déjà stockés ; toute création, mise à jour ou exécution d'un tel job, et
 * toute construction de runtime, répond <strong>501 {@code feature_disabled}</strong>
 * ({@value #BUILD_FEATURE}).
 */
@Data
public class RuntimeOptions extends Options {

    /** La fonction que nomme la réponse 501 d'une construction de runtime. */
    public static final String BUILD_FEATURE = "runtime-build";

    private String script;
    private String dockerfile;
    private String technicalName;
}
