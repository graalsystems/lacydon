package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * A SCIM token just created or rotated (ADR 0121 §2): returned in clear text ONCE only, with the configuration
 * that only keeps its digest.
 */
public record ScimToken(String token, ScimConfiguration configuration) {

    /** The prefix of every SCIM token: it tells it apart from a JWT and makes it detectable by a secret scan. */
    public static final String PREFIX = "graal_scim_";

    @Override
    public String toString() {
        // Never the token in a log.
        return "ScimToken[configuration=" + this.configuration + "]";
    }
}
