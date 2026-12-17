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

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Les URL de la console ({@code keycloak.ui-redirect-uris} : l'hôte applicatif PUIS ses alias, ADR 0128)
 * admises par le client public {@code graal-ui} de CHAQUE realm — y compris ceux créés avant un changement
 * d'hôte. Le provisionnement d'un locataire ne pose ces URL qu'à la création du realm : sans cette
 * convergence, un locataire existant ne pourrait plus se connecter depuis le nouvel hôte
 * ({@code invalid_redirect_uri}, puis CORS refusé sur l'échange du code).
 *
 * <p>Pour chaque URL {@code <console>} : la redirection {@code <console>/*}, l'origine web
 * {@code <schéma>://<hôte>[:port]} et — quand le client tient une liste explicite de retours de
 * déconnexion ({@code post.logout.redirect.uris}) — le retour {@code <console>/*}. Une liste absente ou
 * {@code +} (« les mêmes que les redirections », le défaut de Keycloak pour un client créé par l'API) suit
 * déjà les redirections : elle n'est pas touchée.</p>
 *
 * <p>ADDITIF et idempotent, comme {@link UiClientRedirects} : le document client est relu entier et
 * renvoyé entier ; rien n'est retiré (l'ancien hôte, le domaine personnalisé d'un locataire, les rappels du
 * connecteur MCP restent) ; aucun client n'est créé ; un realm sans client public {@code graal-ui}, ou dont
 * les redirections valent {@code *} (installation non configurée), est laissé tel quel. Rien n'est écrit
 * quand le realm est conforme.</p>
 */
@Slf4j
public final class UiClientConsoleUrls {

    static final String POST_LOGOUT = "post.logout.redirect.uris";

    private UiClientConsoleUrls() {
    }

    /**
     * Les URL de console d'un CSV ({@code https://data.example.com,https://app.example.com}) : schéma
     * {@code http(s)} et hôte exigés, {@code /} ou {@code /*} final retiré, doublons écartés. Une entrée
     * qui n'est pas une URL de console (joker au milieu, autre schéma) est ignorée et le dit.
     */
    public static List<String> parse(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        Set<String> urls = new LinkedHashSet<>();
        for (String raw : csv.split(",")) {
            String url = raw.trim();
            if (url.endsWith("/*")) {
                url = url.substring(0, url.length() - 2);
            }
            while (url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }
            if (url.isEmpty()) {
                continue;
            }
            if (origin(url).isEmpty() || url.contains("*")) {
                log.warn("keycloak.ui-redirect-uris : {} n'est pas une URL de console (http(s)://hôte[:port][/chemin]) — ignorée", raw.trim());
                continue;
            }
            urls.add(url);
        }
        return List.copyOf(urls);
    }

    /** {@code <schéma>://<hôte>[:port]} d'une URL de console, vide si ce n'en est pas une. */
    static Optional<String> origin(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!Set.of("http", "https").contains(scheme) || uri.getHost() == null || uri.getUserInfo() != null) {
                return Optional.empty();
            }
            return Optional.of(scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (uri.getPort() < 0 ? "" : ":" + uri.getPort()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Un tour sur tous les realms hors {@code master}. Rend les changements faits. */
    public static List<String> converge(RealmAdmin admin, String uiClientId, List<String> consoleUrls) {
        List<String> changes = new ArrayList<>();
        if (consoleUrls.isEmpty() || uiClientId.isBlank()) {
            return changes;
        }
        for (String realm : admin.realms()) {
            if ("master".equals(realm)) {
                continue;
            }
            try {
                convergeRealm(admin, realm, uiClientId, consoleUrls).ifPresent(changes::add);
            } catch (RuntimeException e) {
                // Un realm en défaut ne doit pas empêcher les suivants ; le tour suivant réessaie.
                log.warn("realm {} : URL de console non ajoutées à {} ce tour-ci : {}", realm, uiClientId, e.toString());
            }
        }
        return changes;
    }

    private static Optional<String> convergeRealm(RealmAdmin admin, String realm, String uiClientId, List<String> consoleUrls) {
        Optional<ObjectNode> found = admin.client(realm, uiClientId);
        if (found.isEmpty() || !found.get().path("publicClient").asBoolean(false)) {
            return Optional.empty();
        }
        ObjectNode live = found.get();
        Set<String> redirects = strings(live.path("redirectUris"));
        if (redirects.contains("*")) {
            return Optional.empty();
        }
        Set<String> origins = strings(live.path("webOrigins"));
        List<String> added = new ArrayList<>();

        List<String> missingRedirects = consoleUrls.stream().map(u -> u + "/*").filter(u -> !redirects.contains(u)).toList();
        if (!missingRedirects.isEmpty()) {
            redirects.addAll(missingRedirects);
            var array = live.putArray("redirectUris");
            redirects.forEach(array::add);
            added.add("+" + missingRedirects.size() + " redirectUris");
        }

        if (!origins.contains("*")) {
            List<String> missingOrigins = consoleUrls.stream().map(u -> origin(u).orElseThrow()).distinct()
                    .filter(o -> !origins.contains(o)).toList();
            if (!missingOrigins.isEmpty()) {
                origins.addAll(missingOrigins);
                var array = live.putArray("webOrigins");
                origins.forEach(array::add);
                added.add("+" + missingOrigins.size() + " webOrigins");
            }
        }

        JsonNode attributes = live.path("attributes");
        String postLogout = attributes.isObject() ? attributes.path(POST_LOGOUT).asString("") : "";
        if (!postLogout.isBlank() && !postLogout.trim().startsWith("+")) {
            Set<String> logouts = new LinkedHashSet<>(Arrays.stream(postLogout.split("##")).map(String::trim).filter(s -> !s.isEmpty()).toList());
            List<String> missingLogouts = consoleUrls.stream().map(u -> u + "/*").filter(u -> !logouts.contains(u)).toList();
            if (!missingLogouts.isEmpty()) {
                logouts.addAll(missingLogouts);
                ((ObjectNode) attributes).put(POST_LOGOUT, String.join("##", logouts));
                added.add("+" + missingLogouts.size() + " " + POST_LOGOUT);
            }
        }

        if (added.isEmpty()) {
            return Optional.empty();
        }
        admin.updateClient(realm, live.path("id").asString(), live);
        return Optional.of("realm " + realm + " : client " + uiClientId + " : " + String.join(", ", added) + " (URL de console)");
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> set = new LinkedHashSet<>();
        if (array.isArray()) {
            array.forEach(u -> set.add(u.asString()));
        }
        return set;
    }
}
