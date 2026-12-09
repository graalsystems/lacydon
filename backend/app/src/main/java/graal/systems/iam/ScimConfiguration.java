package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * La configuration SCIM d'un locataire (ADR 0121, {@code s_iam.scim_configuration}) : l'EMPREINTE SHA-256 (hex) de son
 * jeton, jamais le jeton ; ses quatre derniers caractères ; le fournisseur d'identité de liaison (son identifiant est
 * l'alias Keycloak) ; les dates. Sans empreinte, SCIM n'est pas armé : aucun jeton n'est accepté.
 *
 * @param tenantId           le locataire
 * @param tokenHash          empreinte SHA-256 du jeton, en hexadécimal minuscule ; {@code null} : non armé
 * @param tokenLast4         les quatre derniers caractères du jeton
 * @param identityProviderId le fournisseur d'identité de liaison, {@code null} : aucun lien fédéré posé
 * @param created            création de la configuration
 * @param updated            dernière modification
 * @param tokenRotated       dernière création ou rotation du jeton
 * @param lastUsed           dernier appel SCIM authentifié (à la minute près)
 */
public record ScimConfiguration(String tenantId, String tokenHash, String tokenLast4, String identityProviderId,
                                Instant created, Instant updated, Instant tokenRotated, Instant lastUsed) {

    /** Vrai si un jeton est accepté. */
    public boolean armed() {
        return this.tokenHash != null && !this.tokenHash.isEmpty();
    }

    /** La configuration d'un locataire qui n'en a aucune : non armée, sans fournisseur. */
    public static ScimConfiguration none(String tenantId) {
        return new ScimConfiguration(tenantId, null, null, null, null, null, null, null);
    }
}
