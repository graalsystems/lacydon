package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.Map;

/**
 * A tenant's external vault as the database keeps it (ADR 0095, table {@code s_system.secret_store}): the
 * provider, where writes go, the NON-secret parameters, and the connection credentials SEALED by the
 * in-database vault ({@code enc:v2:}, a single JSON value) — never in clear text, never returned.
 */
public record SecretStoreSettings(String tenantId, String provider, String writes, Map<String, String> parameters,
                                  String sealedCredentials, Instant created, Instant updated) {

    public static final String DATABASE = "database";
    public static final String EXTERNAL = "external";

    public SecretStoreSettings {
        parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
    }

    public boolean writesExternal() {
        return EXTERNAL.equals(this.writes);
    }

    /** The AES-GCM associated data of the sealed credentials: they do not open under another key or another tenant. */
    public static String credentialsKey(String tenantId) {
        return "secret-store:" + tenantId + ":credentials";
    }
}
