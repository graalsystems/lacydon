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
 * Thrown by a port stub without an adapter: the feature exists in the contract but is not
 * wired in this installation.
 *
 * <p>Rule 2 of {@code CLAUDE.md}: <strong>a turned-off feature answers 501 {@code feature_disabled},
 * never 404</strong>. A 404 would say "this resource does not exist", which is false and pushes the
 * front end to treat the case as a business error; a 501 says "not implemented here", which the
 * client generated from {@code merged.yaml} can tell apart.</p>
 *
 * <p>The translation into an HTTP response is done by
 * {@code graal.systems.app.disabled.FeatureDisabledWebExceptionHandler}.</p>
 */
@Getter
public class FeatureDisabledException extends RuntimeException {

    /** Stable code, the one expected by the contract. */
    public static final String CODE = "feature_disabled";

    private final String feature;

    public FeatureDisabledException(String feature) {
        super("feature_disabled: " + feature);
        this.feature = feature;
    }

    public Error getError() {
        Error error = new Error();
        error.setCode(CODE);
        error.setMessage("The feature '%s' is not enabled on this installation.".formatted(this.feature));
        return error;
    }
}
