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
 * Rapproche le realm VIVANT de son export versionné ({@code deploy/keycloak/realm-export.admin.json},
 * rendu par le chart) — dette 1 de {@code deploy/CLAUDE.md}, 2026-10-06.
 *
 * <p>{@code kc.sh start --import-realm} n'importe que les realms ABSENTS : passé le premier démarrage,
 * une modification de l'export (une URI de redirection, un thème) était ignorée en silence. Ici, et
 * seulement pour ce qui est de la CONFIGURATION :</p>
 * <ul>
 *   <li>réglages du realm de {@link #REALM_FIELDS} (thème, langues, politique de connexion…) ;</li>
 *   <li>rôles du realm : créés s'ils manquent, description alignée — jamais supprimés ;</li>
 *   <li>clients existants : champs de {@link #CLIENT_FIELDS} et attributs nommés par l'export
 *       (ajoutés ou alignés, jamais retirés) ; un client PUBLIC absent est créé ; un client
 *       CONFIDENTIEL absent ne l'est pas (son secret et son compte de service viennent de l'import
 *       initial ; on le signale).</li>
 * </ul>
 * <p>Jamais : les utilisateurs, les mots de passe, les secrets de client, le type public/confidentiel,
 * le SMTP, les fournisseurs d'identité, une suppression. Une valeur qui porte encore un {@code ${…}}
 * (substitué par Keycloak à l'import, pas par le chart) n'est jamais poussée. Idempotent : rien n'est
 * écrit quand le vivant est déjà conforme.</p>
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

    /** Ce qu'un client créé n'emporte jamais de l'export. */
    static final Set<String> NEVER_CREATED_WITH = Set.of("id", "secret");

    private RealmReconciler() {
    }

    /** Rapproche, et rend la liste des changements faits (vide : le vivant était conforme). */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin) {
        return reconcile(export, admin, "", List.of());
    }

    /**
     * Comme {@link #reconcile(JsonNode, RealmAdmin)}, mais le client {@code uiClientId} veut les
     * {@code redirectUris} de l'export ET {@code extraRedirectUris} (les rappels du connecteur claude.ai,
     * posés aussi sur les realms des tenants par {@link UiClientRedirects}) : sans cela les deux boucles se
     * défont l'une l'autre toutes les deux minutes.
     */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin, String uiClientId,
                                         List<String> extraRedirectUris) {
        return reconcile(export, admin, uiClientId, extraRedirectUris, List.of());
    }

    /**
     * Comme {@link #reconcile(JsonNode, RealmAdmin, String, List)}, et le client {@code uiClientId} veut EN
     * PLUS les URL de la console de graal-api ({@code keycloak.ui-redirect-uris}, ADR 0128) — redirection
     * {@code <console>/*}, origine web, retour de déconnexion quand l'export en tient une liste —, celles que
     * {@link UiClientConsoleUrls} pose sur tous les realms : un export qui ne nommerait pas encore le nouvel hôte
     * (chart Keycloak synchronisé après celui de graal) ne le retire plus toutes les deux minutes.
     */
    public static List<String> reconcile(JsonNode export, RealmAdmin admin, String uiClientId,
                                         List<String> extraRedirectUris, List<String> consoleUrls) {
        String realm = export.path("realm").asString("");
        if (realm.isBlank()) {
            throw new IllegalArgumentException("export de realm sans champ `realm`");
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
            changed.forEach(f -> changes.add("realm " + realm + " : " + f));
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
                changes.add("rôle " + name + " : créé");
            } else if (role.has("description") && !Objects.equals(role.get("description"), live.get().get("description"))) {
                ObjectNode updated = live.get();
                updated.set("description", role.get("description"));
                admin.updateRole(realm, name, updated);
                changes.add("rôle " + name + " : description");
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
                    changes.add("client " + clientId + " : créé (public)");
                } else {
                    log.warn("realm {} : le client confidentiel {} de l'export est ABSENT du realm vivant — il n'est pas créé ici "
                            + "(son secret et son compte de service viennent de l'import initial)", realm, clientId);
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
                changed.forEach(f -> changes.add("client " + clientId + " : " + f));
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
     * L'export du client de la console, augmenté des URL de console de graal-api : redirections et origines
     * (seulement si l'export les nomme, et jamais à côté d'un joker {@code *}), retours de déconnexion
     * (seulement si l'export en tient une liste explicite, ni vide ni {@code +}).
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

    /** Copie dans {@code live} les champs de {@code fields} présents dans l'export et différents ; rend leurs noms. */
    private static List<String> copy(JsonNode desired, ObjectNode live, List<String> fields, String where) {
        List<String> changed = new ArrayList<>();
        for (String field : fields) {
            JsonNode value = desired.get(field);
            if (value == null || same(value, live.get(field))) {
                continue;
            }
            if (placeholder(value)) {
                log.warn("{} : `{}` porte encore un ${…} — jamais poussé", where, field);
                continue;
            }
            live.set(field, value.deepCopy());
            changed.add(field);
        }
        return changed;
    }

    /** Ajoute ou aligne les attributs NOMMÉS par l'export ; les autres restent tels quels. */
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
                log.warn("{} : l'attribut `{}` porte encore un ${…} — jamais poussé", where, e.getKey());
                return;
            }
            target.set(e.getKey(), e.getValue().deepCopy());
            changed.add("attributes." + e.getKey());
        });
        return changed;
    }

    /**
     * Égalité d'un champ voulu et du vivant. Une liste de chaînes se compare comme un ENSEMBLE :
     * Keycloak range {@code supportedLocales}, {@code redirectUris}, {@code webOrigins} et
     * {@code eventsListeners} dans des ensembles et les rend dans SON ordre ({@code ["en", "fr"]} pour
     * un export {@code ["fr", "en"]}) — comparées dans l'ordre, elles étaient réécrites à chaque tour
     * (mesuré sur k3d le 2026-10-06).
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
