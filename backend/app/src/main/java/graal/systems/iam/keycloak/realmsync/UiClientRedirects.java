package graal.systems.iam.keycloak.realmsync;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Adds EXACT {@code redirectUris} to the public client {@code graal-ui} of each realm — the callback of the
 * claude.ai connector of the MCP server (RFC 8252 / MCP Authorization spec) — without changing anything else.
 *
 * <p>Additive and idempotent by construction: the client document is read WHOLE and sent back whole, with
 * as only difference the union of the {@code redirectUris}; {@code directAccessGrantsEnabled}, the
 * {@code webOrigins}, the attributes (PKCE) and the secret if any are never touched; nothing is
 * removed; no client is created. A realm without a public client {@code graal-ui} is left as is.
 * A client whose URIs are already {@code *} (unconfigured installation) is not changed.</p>
 */
@Slf4j
public final class UiClientRedirects {

    private UiClientRedirects() {
    }

    /** A round over all the realms except {@code master}. Returns the changes made. */
    public static List<String> extend(RealmAdmin admin, String uiClientId, List<String> extras) {
        List<String> changes = new ArrayList<>();
        if (extras.isEmpty() || uiClientId.isBlank()) {
            return changes;
        }
        for (String realm : admin.realms()) {
            if ("master".equals(realm)) {
                continue;
            }
            try {
                extendRealm(admin, realm, uiClientId, extras).ifPresent(changes::add);
            } catch (RuntimeException e) {
                // A faulty realm must not block the following ones.
                log.warn("realm {}: connector callbacks not added this round: {}", realm, e.toString());
            }
        }
        return changes;
    }

    private static Optional<String> extendRealm(RealmAdmin admin, String realm, String uiClientId, List<String> extras) {
        Optional<ObjectNode> found = admin.client(realm, uiClientId);
        if (found.isEmpty() || !found.get().path("publicClient").asBoolean(false)) {
            return Optional.empty();
        }
        ObjectNode live = found.get();
        JsonNode current = live.path("redirectUris");
        Set<String> uris = new LinkedHashSet<>();
        if (current.isArray()) {
            current.forEach(u -> uris.add(u.asString()));
        }
        if (uris.contains("*")) {
            return Optional.empty();
        }
        List<String> missing = extras.stream().filter(u -> !uris.contains(u)).toList();
        if (missing.isEmpty()) {
            return Optional.empty();
        }
        if (!"S256".equals(live.path("attributes").path("pkce.code.challenge.method").asString(""))) {
            log.warn("realm {}: {} does not enforce PKCE S256 — not fixed here (the MCP server requires it on the client side)", realm, uiClientId);
        }
        uris.addAll(missing);
        var array = live.putArray("redirectUris");
        uris.forEach(array::add);
        admin.updateClient(realm, live.path("id").asString(), live);
        return Optional.of("realm " + realm + ": client " + uiClientId + ": +" + missing.size() + " redirectUris");
    }
}
