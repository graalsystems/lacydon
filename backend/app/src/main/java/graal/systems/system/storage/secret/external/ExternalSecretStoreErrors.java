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
 * Les échecs nommés des coffres externes (ADR 0095). Un message ne porte jamais un identifiant ni un corps de réponse
 * du coffre : le statut HTTP, le type d'erreur, la référence de la valeur — rien d'autre.
 */
final class ExternalSecretStoreErrors {

    /** Un segment de chemin ou de nom sûr : lettres, chiffres, {@code _ - .}. */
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

    /** Le statut d'une réponse du coffre, nommé : 401/403 refus, 404 absence, le reste injoignable. */
    static InternalException ofStatus(String provider, int status, String reference) {
        if (status == 401 || status == 403) {
            return denied(provider, "HTTP " + status + " (credentials refused or rights missing)");
        }
        if (status == 404 && reference != null) {
            return missing(provider, reference);
        }
        return unavailable(provider, "HTTP " + status);
    }

    /** Refuse un paramètre inconnu : une faute de frappe ne doit pas passer pour un défaut. */
    static void onlyKnown(java.util.Map<String, String> parameters, Set<String> known) {
        for (String key : parameters.keySet()) {
            if (!known.contains(key)) {
                throw invalid("unknown parameter " + key + " (expected " + new java.util.TreeSet<>(known) + ")");
            }
        }
    }

    /** Un segment d'identifiant (locataire, secret) rendu sûr pour un chemin ou un nom. */
    static String safe(String raw) {
        String s = raw.replaceAll("[^A-Za-z0-9_.-]", "-");
        return s.isEmpty() ? "-" : s;
    }
}
