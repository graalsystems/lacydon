package graal.systems.system.storage.secret.external;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.StandardErrorCodes;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * The explicit failures of external vaults (ADR 0095). A message never carries an ID or a response body
 * from the vault: the HTTP status, the error type, the value's reference — nothing else.
 */
final class ExternalSecretStoreErrors {

    /** A safe path or name segment: letters, digits, {@code _ - .}. */
    static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    private ExternalSecretStoreErrors() {
    }

    static InternalException invalid(String message) {
        return StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException(message);
    }

    static InternalException unavailable(String provider, String detail) {
        return StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway(provider, detail);
    }

    static InternalException denied(String provider, String detail) {
        return StandardErrorCodes.SECRET_STORE_DENIED.badGateway(provider, detail);
    }

    static InternalException missing(String provider, String reference) {
        return StandardErrorCodes.SECRET_STORE_VALUE_MISSING.badGateway(provider, reference);
    }

    /** The status of a vault response, named: 401/403 refusal, 404 absence, the rest unreachable. */
    static InternalException ofStatus(String provider, int status, String reference) {
        if (status == 401 || status == 403) {
            return denied(provider, "HTTP " + status + " (credentials refused or rights missing)");
        }
        if (status == 404 && reference != null) {
            return missing(provider, reference);
        }
        return unavailable(provider, "HTTP " + status);
    }

    /** Refuses an unknown parameter: a typo must not pass for a default. */
    static void onlyKnown(java.util.Map<String, String> parameters, Set<String> known) {
        for (String key : parameters.keySet()) {
            if (!known.contains(key)) {
                throw invalid("unknown parameter " + key + " (expected " + new java.util.TreeSet<>(known) + ")");
            }
        }
    }

    /** An ID segment (tenant, secret) made safe for a path or a name. */
    static String safe(String raw) {
        String s = raw.replaceAll("[^A-Za-z0-9_.-]", "-");
        return s.isEmpty() ? "-" : s;
    }
}
