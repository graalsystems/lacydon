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
 * The console URLs ({@code keycloak.ui-redirect-uris}: the application host THEN its aliases, ADR 0128)
 * accepted by the public client {@code graal-ui} of EVERY realm — including those created before a change
 * of host. Tenant provisioning only sets these URLs when the realm is created: without this
 * convergence, an existing tenant could no longer log in from the new host
 * ({@code invalid_redirect_uri}, then CORS refused on the code exchange).
 *
 * <p>For each URL {@code <console>}: the redirect {@code <console>/*}, the web origin
 * {@code <scheme>://<host>[:port]} and — when the client holds an explicit list of logout
 * returns ({@code post.logout.redirect.uris}) — the return {@code <console>/*}. An absent list or
 * {@code +} ("the same as the redirects", Keycloak's default for a client created through the API) already
 * follows the redirects: it is not touched.</p>
 *
 * <p>ADDITIVE and idempotent, like {@link UiClientRedirects}: the client document is read whole and
 * sent back whole; nothing is removed (the old host, a tenant's custom domain, the callbacks of the
 * MCP connector remain); no client is created; a realm without a public client {@code graal-ui}, or whose
 * redirects are {@code *} (unconfigured installation), is left as is. Nothing is written
 * when the realm conforms.</p>
 */
@Slf4j
public final class UiClientConsoleUrls {

    static final String POST_LOGOUT = "post.logout.redirect.uris";

    private UiClientConsoleUrls() {
    }

    /**
     * The console URLs from a CSV ({@code https://data.example.com,https://app.example.com}): scheme
     * {@code http(s)} and host required, trailing {@code /} or {@code /*} removed, duplicates discarded. An entry
     * that is not a console URL (wildcard in the middle, other scheme) is ignored and says so.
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
                log.warn("keycloak.ui-redirect-uris: {} is not a console URL (http(s)://host[:port][/path]) — ignored", raw.trim());
                continue;
            }
            urls.add(url);
        }
        return List.copyOf(urls);
    }

    /** {@code <scheme>://<host>[:port]} of a console URL, empty if it is not one. */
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

    /** A round over all the realms except {@code master}. Returns the changes made. */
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
                // A faulty realm must not block the following ones; the next round retries.
                log.warn("realm {}: console URLs not added to {} this round: {}", realm, uiClientId, e.toString());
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
        return Optional.of("realm " + realm + ": client " + uiClientId + ": " + String.join(", ", added) + " (console URL)");
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> set = new LinkedHashSet<>();
        if (array.isArray()) {
            array.forEach(u -> set.add(u.asString()));
        }
        return set;
    }
}
