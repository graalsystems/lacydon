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
 * Ajoute des {@code redirectUris} EXACTES au client public {@code graal-ui} de chaque realm — le rappel du
 * connecteur claude.ai du serveur MCP (RFC 8252 / spec MCP Authorization) — sans rien changer d'autre.
 *
 * <p>Additif et idempotent par construction : le document client est relu ENTIER et renvoyé entier, avec
 * pour seule différence l'union des {@code redirectUris} ; {@code directAccessGrantsEnabled}, les
 * {@code webOrigins}, les attributs (PKCE) et le secret éventuel ne sont jamais touchés ; rien n'est
 * retiré ; aucun client n'est créé. Un realm sans client public {@code graal-ui} est laissé tel quel.
 * Un client dont les URI sont déjà {@code *} (installation non configurée) n'est pas modifié.</p>
 */
@Slf4j
public final class UiClientRedirects {

    private UiClientRedirects() {
    }

    /** Un tour sur tous les realms hors {@code master}. Rend les changements faits. */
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
                // Un realm en défaut ne doit pas empêcher les suivants.
                log.warn("realm {} : rappels du connecteur non ajoutés ce tour-ci : {}", realm, e.toString());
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
            log.warn("realm {} : {} n'impose pas PKCE S256 — non corrigé ici (le serveur MCP l'exige côté client)", realm, uiClientId);
        }
        uris.addAll(missing);
        var array = live.putArray("redirectUris");
        uris.forEach(array::add);
        admin.updateClient(realm, live.path("id").asString(), live);
        return Optional.of("realm " + realm + " : client " + uiClientId + " : +" + missing.size() + " redirectUris");
    }
}
