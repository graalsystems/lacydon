package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Group;
import graal.systems.core.Metadata;
import graal.systems.core.User;

/**
 * Où SCIM pose ses marques sur les fiches graal (ADR 0121 §3 et §4) : {@code User.origin = scim},
 * {@code metadata.external_id} ; pour un groupe, {@code metadata.origin = scim} et {@code metadata.external_id}.
 */
public final class ScimAttributes {

    /** L'origine d'une fiche posée par SCIM ({@code User.origin}, {@code Group.metadata.origin}). */
    public static final String ORIGIN = "scim";
    /** Clé de métadonnées : l'origine d'un groupe. */
    public static final String META_ORIGIN = "origin";
    /** Clé de métadonnées : l'{@code externalId} SCIM (pour Entra, l'objectId de la personne ou du groupe). */
    public static final String META_EXTERNAL_ID = "external_id";
    /** Clé de métadonnées : le {@code userName} SCIM tel qu'envoyé (le compte Keycloak le met en minuscules). */
    public static final String META_USER_NAME = "scim_user_name";
    /** Clé de métadonnées : l'état {@code active} SCIM (booléen). */
    public static final String META_ACTIVE = "scim_active";
    /** Clé de métadonnées : le {@code displayName} SCIM d'un utilisateur. */
    public static final String META_DISPLAY_NAME = "scim_display_name";

    private ScimAttributes() {
    }

    /** Vrai pour un groupe géré par l'annuaire : en lecture seule hors SCIM (409 GROUP_MANAGED_BY_SCIM). */
    public static boolean isScimGroup(Group group) {
        return group != null && ORIGIN.equals(text(group.getMetadata(), META_ORIGIN));
    }

    /** Vrai pour un utilisateur provisionné (ou adopté) par SCIM. */
    public static boolean isScimUser(User user) {
        return user != null && ORIGIN.equals(user.getOrigin());
    }

    /** La valeur texte d'une clé de métadonnées, ou {@code null}. */
    public static String text(Metadata metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.any().get(key);
        return value == null ? null : value.toString();
    }
}
