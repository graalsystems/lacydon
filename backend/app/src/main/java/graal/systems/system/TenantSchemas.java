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
 * Le schéma (Trino) / namespace (Iceberg) d'un locataire dans le catalogue Iceberg de la plateforme :
 * {@code t_} + son identifiant réduit à {@code [a-z0-9_]}, 63 caractères au plus (ADR 0020, 0029).
 * UNE définition, partagée par le moteur SQL (Trino) et la façade REST Iceberg : si elles divergeaient,
 * un locataire lirait par l'une ce que l'autre range ailleurs.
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
