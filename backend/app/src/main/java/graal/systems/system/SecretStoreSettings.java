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
 * Le coffre externe d'un locataire tel que la base le garde (ADR 0095, table {@code s_system.secret_store}) : le
 * fournisseur, où vont les écritures, les paramètres NON secrets, et les identifiants de connexion SCELLÉS par le
 * coffre en base ({@code enc:v2:}, une seule valeur JSON) — jamais en clair, jamais rendus.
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

    /** La donnée associée AES-GCM des identifiants scellés : ils ne s'ouvrent pas sous une autre clé ni un autre locataire. */
    public static String credentialsKey(String tenantId) {
        return "secret-store:" + tenantId + ":credentials";
    }
}
