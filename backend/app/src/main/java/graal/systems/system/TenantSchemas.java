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

import graal.systems.core.Tenant;

import java.util.Locale;

/**
 * The schema (Trino) / namespace (Iceberg) of a tenant in the platform's Iceberg catalog:
 * {@code t_} + its id reduced to {@code [a-z0-9_]}, 63 characters at most (ADR 0020, 0029).
 * ONE definition, shared by the SQL engine (Trino) and the Iceberg REST façade: if they diverged,
 * a tenant would read through one what the other stores elsewhere.
 */
public final class TenantSchemas {

    private TenantSchemas() {
    }

    public static String of(Tenant tenant) {
        return of(tenant.getId());
    }

    public static String of(String tenantId) {
        String schema = "t_" + tenantId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return schema.length() > 63 ? schema.substring(0, 63) : schema;
    }
}
