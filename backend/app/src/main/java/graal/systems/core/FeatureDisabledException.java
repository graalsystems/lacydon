package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;

/**
 * Levee par un bouchon de port sans adaptateur : la fonction existe dans le contrat mais n'est pas
 * branchee dans cette installation.
 *
 * <p>Regle 2 de {@code CLAUDE.md} : <strong>une fonction coupee repond 501 {@code feature_disabled},
 * jamais 404</strong>. Un 404 dirait « cette ressource n'existe pas », ce qui est faux et pousse le
 * front a traiter le cas comme une erreur metier ; un 501 dit « pas implemente ici », ce que le
 * client genere depuis {@code merged.yaml} sait distinguer.</p>
 *
 * <p>La traduction en reponse HTTP est faite par
 * {@code graal.systems.app.disabled.FeatureDisabledWebExceptionHandler}.</p>
 */
@Getter
public class FeatureDisabledException extends RuntimeException {

    /** Code stable, celui attendu par le contrat. */
    public static final String CODE = "feature_disabled";

    private final String feature;

    public FeatureDisabledException(String feature) {
        super("feature_disabled: " + feature);
        this.feature = feature;
    }

    public Error getError() {
        Error error = new Error();
        error.setCode(CODE);
        error.setMessage("La fonction « %s » n'est pas activée sur cette installation.".formatted(this.feature));
        return error;
    }
}
