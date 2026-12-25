package graal.systems.core;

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

import java.util.Locale;

/** What a tenant's identifier names once it is used as a name elsewhere. */
public final class TenantIdentifiers {

    private TenantIdentifiers() {
    }

    /**
     * The tenant's schema in the lake. It is the coarsest of the names made from the identifier (the buckets keep
     * it as it is): two identifiers with the same schema are the same identifier.
     */
    public static String lakeSchema(String tenantId) {
        String schema = "t_" + tenantId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return schema.length() > 63 ? schema.substring(0, 63) : schema;
    }
}
