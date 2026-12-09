package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * Un propriétaire ou un steward du catalogue : un utilisateur ou un groupe du locataire (2026-10-19).
 * {@code type} est une liste fermée ; l'existence du principal n'est pas vérifiée ici (un groupe peut
 * venir d'un fournisseur d'identité fédéré).
 */
public record CatalogPrincipal(String type, String id) {

    public static final String USER = "user";
    public static final String GROUP = "group";
    public static final Set<String> TYPES = Set.of(USER, GROUP);

    /** {@code user:<id>} — la forme des facettes et des filtres de recherche. */
    public String key() {
        return this.type + ":" + this.id;
    }
}
