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
 * Un jeton SCIM venant d'être créé ou tourné (ADR 0121 §2) : rendu en clair UNE seule fois, avec la configuration
 * qui n'en garde que l'empreinte.
 */
public record ScimToken(String token, ScimConfiguration configuration) {

    /** Le préfixe de tout jeton SCIM : il le distingue d'un JWT et le rend repérable par un balayage de secrets. */
    public static final String PREFIX = "graal_scim_";

    @Override
    public String toString() {
        // Jamais le jeton dans un journal.
        return "ScimToken[configuration=" + this.configuration + "]";
    }
}
