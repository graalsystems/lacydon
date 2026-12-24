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
 * Where SCIM puts its marks on graal records (ADR 0121 §3 and §4): {@code User.origin = scim},
 * {@code metadata.external_id}; for a group, {@code metadata.origin = scim} and {@code metadata.external_id}.
 */
public final class ScimAttributes {

    /** The origin of a record set by SCIM ({@code User.origin}, {@code Group.metadata.origin}). */
    public static final String ORIGIN = "scim";
    /** Metadata key: the origin of a group. */
    public static final String META_ORIGIN = "origin";
    /** Metadata key: the SCIM {@code externalId} (for Entra, the objectId of the person or the group). */
    public static final String META_EXTERNAL_ID = "external_id";
    /** Metadata key: the SCIM {@code userName} as sent (the Keycloak account lower-cases it). */
    public static final String META_USER_NAME = "scim_user_name";
    /** Metadata key: the SCIM {@code active} state (boolean). */
    public static final String META_ACTIVE = "scim_active";
    /** Metadata key: the SCIM {@code displayName} of a user. */
    public static final String META_DISPLAY_NAME = "scim_display_name";

    private ScimAttributes() {
    }

    /** True for a group managed by the directory: read-only outside SCIM (409 GROUP_MANAGED_BY_SCIM). */
    public static boolean isScimGroup(Group group) {
        return group != null && ORIGIN.equals(text(group.getMetadata(), META_ORIGIN));
    }

    /** True for a user provisioned (or adopted) by SCIM. */
    public static boolean isScimUser(User user) {
        return user != null && ORIGIN.equals(user.getOrigin());
    }

    /** The text value of a metadata key, or {@code null}. */
    public static String text(Metadata metadata, String key) {
        if (metadata == null) {
            return null;
        }
        Object value = metadata.any().get(key);
        return value == null ? null : value.toString();
    }
}
