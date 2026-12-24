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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Reconciles the LIVE realm with its versioned export ({@code deploy/keycloak/realm-export.admin.json},
 * rendered by the chart) — debt 1 of {@code deploy/CLAUDE.md}, 2026-10-06.
 *
 * <p>{@code kc.sh start --import-realm} only imports ABSENT realms: after the first startup,
 * a change to the export (a redirect URI, a theme) was silently ignored. Here, and
 * only for what is CONFIGURATION:</p>
 * <ul>
 *   <li>realm settings of {@link #REALM_FIELDS} (theme, languages, login policy…);</li>
 *   <li>realm roles: created if missing, description aligned — never deleted;</li>
 *   <li>existing clients: fields of {@link #CLIENT_FIELDS} and attributes named by the export
 *       (added or aligned, never removed); an absent PUBLIC client is created; an absent CONFIDENTIAL
 *       client is not (its secret and service account come from the initial
 *       import; it is reported).</li>
 * </ul>
 * <p>Never: users, passwords, client secrets, the public/confidential type,
 * SMTP, identity providers, a deletion. A value that still carries a {@code ${…}}
 * (substituted by Keycloak on import, not by the chart) is never pushed. Idempotent: nothing is
 * written when the live realm already conforms.</p>
 */
@Slf4j
public final class RealmReconciler {

    static final List<String> REALM_FIELDS = List.of("displayName", "displayNameHtml", "loginTheme", "accountTheme",
            "emailTheme", "adminTheme", "internationalizationEnabled", "supportedLocales", "defaultLocale",
            "registrationAllowed", "resetPasswordAllowed", "loginWithEmailAllowed", "duplicateEmailsAllowed",
            "editUsernameAllowed", "rememberMe", "verifyEmail", "bruteForceProtected", "permanentLockout",
            "failureFactor", "eventsEnabled", "eventsExpiration", "eventsListeners", "adminEventsEnabled",
            "adminEventsDetailsEnabled", "sslRequired");

    static final List<String> CLIENT_FIELDS = List.of("name", "description", "enabled", "rootUrl", "baseUrl",
            "adminUrl", "redirectUris", "webOrigins", "standardFlowEnabled", "implicitFlowEnabled",
            "directAccessGrantsEnabled", "serviceAccountsEnabled", "frontchannelLogout");

    /** What a created client never takes from the export. */
    static final Set<String> NEVER_CREATED_WITH = Set.of("id", "secret");

    private RealmReconciler() {
    }

    /** Reconciles, and returns the list of changes made (empty: the live realm conformed). */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin) {
        return reconcile(export, admin, "", List.of());
    }

    /**
     * Like {@link #reconcile(JsonNode, RealmAdmin)}, but the {@code uiClientId} client wants the
     * {@code redirectUris} of the export AND {@code extraRedirectUris} (the callbacks of the claude.ai connector,
     * also set on the tenants' realms by {@link UiClientRedirects}): without this the two loops
     * undo each other every two minutes.
     */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin, String uiClientId,
                                         List<String> extraRedirectUris) {
        return reconcile(export, admin, uiClientId, extraRedirectUris, List.of());
    }

    /**
     * Like {@link #reconcile(JsonNode, RealmAdmin, String, List)}, and the {@code uiClientId} client wants IN
     * ADDITION the URLs of the graal-api console ({@code keycloak.ui-redirect-uris}, ADR 0128) — redirect
     * {@code <console>/*}, web origin, logout return when the export holds a list of them —, those that
     * {@link UiClientConsoleUrls} sets on all the realms: an export that did not yet name the new host
     * (Keycloak chart synchronized after graal's) no longer removes it every two minutes.
     */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin, String uiClientId,
                                         List<String> extraRedirectUris, List<String> consoleUrls) {
        String realm = export.path("realm").asString("");
        if (realm.isBlank()) {
            throw new IllegalArgumentException("realm export without a `realm` field");
        }
        List<String> changes = new ArrayList<>();
        realmSettings(realm, export, admin, changes);
        roles(realm, export, admin, changes);
        clients(realm, export, admin, changes, uiClientId, extraRedirectUris, consoleUrls);
        return changes;
    }

    private static void realmSettings(String realm, JsonNode export, RealmAdmin admin, List<String> changes) {
        ObjectNode live = admin.realm(realm);
        List<String> changed = copy(export, live, REALM_FIELDS, "realm " + realm);
        if (!changed.isEmpty()) {
            admin.updateRealm(realm, live);
            changed.forEach(f -> changes.add("realm " + realm + ": " + f));
        }
    }

    private static void roles(String realm, JsonNode export, RealmAdmin admin, List<String> changes) {
        for (JsonNode role : export.path("roles").path("realm")) {
            String name = role.path("name").asString("");
            if (name.isBlank() || placeholder(role)) {
                continue;
            }
            var live = admin.role(realm, name);
            if (live.isEmpty()) {
                ObjectNode created = (ObjectNode) role.deepCopy();
                created.remove("id");
                admin.createRole(realm, created);
                changes.add("role " + name + ": created");
            } else if (role.has("description") && !Objects.equals(role.get("description"), live.get().get("description"))) {
                ObjectNode updated = live.get();
                updated.set("description", role.get("description"));
                admin.updateRole(realm, name, updated);
                changes.add("role " + name + ": description");
            }
        }
    }

    private static void clients(String realm, JsonNode export, RealmAdmin admin, List<String> changes,
                                String uiClientId, List<String> extraRedirectUris, List<String> consoleUrls) {
        for (JsonNode client : export.path("clients")) {
            String clientId = client.path("clientId").asString("");
            if (clientId.isBlank()) {
                continue;
            }
            var found = admin.client(realm, clientId);
            if (found.isEmpty()) {
                if (client.path("publicClient").asBoolean(false) && !placeholder(client)) {
                    ObjectNode created = (ObjectNode) client.deepCopy();
                    NEVER_CREATED_WITH.forEach(created::remove);
                    admin.createClient(realm, created);
                    changes.add("client " + clientId + ": created (public)");
                } else {
                    log.warn("realm {}: the confidential client {} of the export is MISSING from the live realm — it is not created here "
                            + "(its secret and its service account come from the initial import)", realm, clientId);
                }
                continue;
            }
            ObjectNode live = found.get();
            if (clientId.equals(uiClientId) && !extraRedirectUris.isEmpty() && client.path("redirectUris").isArray()) {
                client = withRedirectUris(client, extraRedirectUris);
            }
            if (clientId.equals(uiClientId) && !consoleUrls.isEmpty()) {
                client = withConsoleUrls(client, consoleUrls);
            }
            List<String> changed = copy(client, live, CLIENT_FIELDS, "client " + clientId);
            changed.addAll(attributes(client, live, "client " + clientId));
            if (!changed.isEmpty()) {
                admin.updateClient(realm, live.path("id").asString(), live);
                changed.forEach(f -> changes.add("client " + clientId + ": " + f));
            }
        }
    }

    private static JsonNode withRedirectUris(JsonNode client, List<String> extras) {
        ObjectNode wanted = (ObjectNode) client.deepCopy();
        Set<String> union = new java.util.LinkedHashSet<>(toSet(client.path("redirectUris")));
        union.addAll(extras);
        var array = wanted.putArray("redirectUris");
        union.forEach(array::add);
        return wanted;
    }

    /**
     * The export of the console client, augmented with graal-api's console URLs: redirects and origins
     * (only if the export names them, and never next to a {@code *} wildcard), logout returns
     * (only if the export holds an explicit list, neither empty nor {@code +}).
     */
    private static JsonNode withConsoleUrls(JsonNode client, List<String> consoleUrls) {
        ObjectNode wanted = (ObjectNode) client.deepCopy();
        if (client.path("redirectUris").isArray() && !toSet(client.path("redirectUris")).contains("*")) {
            Set<String> union = new java.util.LinkedHashSet<>(ordered(client.path("redirectUris")));
            consoleUrls.forEach(u -> union.add(u + "/*"));
            var array = wanted.putArray("redirectUris");
            union.forEach(array::add);
        }
        if (client.path("webOrigins").isArray() && !toSet(client.path("webOrigins")).contains("*")) {
            Set<String> union = new java.util.LinkedHashSet<>(ordered(client.path("webOrigins")));
            consoleUrls.forEach(u -> UiClientConsoleUrls.origin(u).ifPresent(union::add));
            var array = wanted.putArray("webOrigins");
            union.forEach(array::add);
        }
        JsonNode logout = client.path("attributes").path(UiClientConsoleUrls.POST_LOGOUT);
        if (logout.isString() && !logout.asString().isBlank() && !logout.asString().trim().startsWith("+") && !placeholder(logout)) {
            Set<String> union = new java.util.LinkedHashSet<>();
            for (String uri : logout.asString().split("##")) {
                if (!uri.isBlank()) {
                    union.add(uri.trim());
                }
            }
            consoleUrls.forEach(u -> union.add(u + "/*"));
            ((ObjectNode) wanted.get("attributes")).put(UiClientConsoleUrls.POST_LOGOUT, String.join("##", union));
        }
        return wanted;
    }

    private static List<String> ordered(JsonNode array) {
        List<String> list = new ArrayList<>();
        array.forEach(item -> list.add(item.asString()));
        return list;
    }

    /** Copies into {@code live} the {@code fields} present in the export and different; returns their names. */
    private static List<String> copy(JsonNode desired, ObjectNode live, List<String> fields, String where) {
        List<String> changed = new ArrayList<>();
        for (String field : fields) {
            JsonNode value = desired.get(field);
            if (value == null || same(value, live.get(field))) {
                continue;
            }
            if (placeholder(value)) {
                log.warn("{}: `{}` still carries a ${…} — never pushed", where, field);
                continue;
            }
            live.set(field, value.deepCopy());
            changed.add(field);
        }
        return changed;
    }

    /** Adds or aligns the attributes NAMED by the export; the others stay as they are. */
    private static List<String> attributes(JsonNode desired, ObjectNode live, String where) {
        List<String> changed = new ArrayList<>();
        JsonNode wanted = desired.get("attributes");
        if (wanted == null || !wanted.isObject()) {
            return changed;
        }
        JsonNode current = live.get("attributes");
        ObjectNode target = current != null && current.isObject() ? (ObjectNode) current : live.putObject("attributes");
        wanted.properties().forEach(e -> {
            if (same(e.getValue(), target.get(e.getKey()))) {
                return;
            }
            if (placeholder(e.getValue())) {
                log.warn("{}: attribute `{}` still carries a ${…} — never pushed", where, e.getKey());
                return;
            }
            target.set(e.getKey(), e.getValue().deepCopy());
            changed.add("attributes." + e.getKey());
        });
        return changed;
    }

    /**
     * Equality of a wanted field and the live one. A list of strings is compared as a SET:
     * Keycloak stores {@code supportedLocales}, {@code redirectUris}, {@code webOrigins} and
     * {@code eventsListeners} in sets and returns them in ITS order ({@code ["en", "fr"]} for
     * an export {@code ["fr", "en"]}) — compared in order, they were rewritten on every round
     * (measured on k3d on 2026-10-06).
     */
    static boolean same(JsonNode wanted, JsonNode live) {
        if (wanted != null && live != null && wanted.isArray() && live.isArray() && strings(wanted) && strings(live)) {
            return toSet(wanted).equals(toSet(live));
        }
        return Objects.equals(wanted, live);
    }

    private static boolean strings(JsonNode array) {
        for (JsonNode item : array) {
            if (!item.isString()) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> toSet(JsonNode array) {
        Set<String> set = new HashSet<>();
        array.forEach(item -> set.add(item.asString()));
        return set;
    }

    static boolean placeholder(JsonNode value) {
        return value.toString().contains("${");
    }
}
