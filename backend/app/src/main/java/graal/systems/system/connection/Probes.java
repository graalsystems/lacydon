package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.StandardErrorCodes;

/** Ce que partagent les sondes : la politique de destination, les résultats à message FIXE. */
final class Probes {

    /** Au-delà, un fichier distant n'est pas lu pour un aperçu. */
    static final long MAX_PREVIEW_BYTES = 32L * 1024 * 1024;

    private Probes() {
    }

    static String checkHost(DestinationPolicy policy, String host) {
        try {
            return policy.check(host);
        } catch (DestinationPolicy.RefusedDestinationException e) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException(e.getMessage()
                    + " (graal-api refuses private, loopback and cluster addresses unless the operator opens them: graal.connections.allowed-cidrs)");
        }
    }

    static ConnectionTestResult result(boolean ok, long start, String message, String server) {
        ConnectionTestResult r = new ConnectionTestResult();
        r.setOk(ok);
        r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
        r.setMessage(message);
        r.setServer(server);
        return r;
    }

    /** Le chemin de base de la connexion, puis l'objet demandé, sans « .. » (déjà validés). */
    static String join(String base, String object) {
        String b = base == null || base.isBlank() ? "/" : base.startsWith("/") ? base : "/" + base;
        if (object == null || object.isBlank()) {
            return b;
        }
        String o = object.startsWith("/") ? object.substring(1) : object;
        return (b.endsWith("/") ? b : b + "/") + o;
    }
}
