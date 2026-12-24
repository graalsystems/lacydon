// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak.realmsync;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 1 of {@code deploy/CLAUDE.md} (2026-10-06): the live realm reconciled with its export —
 * configuration only, never a secret or a user, never a deletion, idempotent.
 */
class RealmReconcilerTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /** An in-memory Keycloak, which records each write. */
    static final class FakeAdmin implements RealmAdmin {
        ObjectNode realm;
        final Map<String, ObjectNode> clients = new LinkedHashMap<>();
        final Map<String, ObjectNode> roles = new LinkedHashMap<>();
        final List<String> writes = new ArrayList<>();
        List<String> realmNames = List.of();
        /** Clients of the OTHER realms (realm, then clientId), for additive reconciliation. */
        final Map<String, Map<String, ObjectNode>> others = new LinkedHashMap<>();

        @Override
        public List<String> realms() {
            return this.realmNames;
        }

        @Override
        public ObjectNode realm(String name) {
            return this.realm.deepCopy();
        }

        @Override
        public void updateRealm(String name, ObjectNode representation) {
            this.realm = representation.deepCopy();
            this.writes.add("realm");
        }

        @Override
        public Optional<ObjectNode> client(String name, String clientId) {
            if (this.others.containsKey(name)) {
                return Optional.ofNullable(this.others.get(name).get(clientId)).map(ObjectNode::deepCopy);
            }
            return Optional.ofNullable(this.clients.get(clientId)).map(ObjectNode::deepCopy);
        }

        @Override
        public void updateClient(String name, String id, ObjectNode representation) {
            if (this.others.containsKey(name)) {
                this.others.get(name).put(representation.path("clientId").asString(), representation.deepCopy());
                this.writes.add(name + " client " + id);
                return;
            }
            this.clients.put(representation.path("clientId").asString(), representation.deepCopy());
            this.writes.add("client " + id);
        }

        @Override
        public void createClient(String name, ObjectNode representation) {
            this.clients.put(representation.path("clientId").asString(), representation.deepCopy());
            this.writes.add("create client " + representation.path("clientId").asString());
        }

        @Override
        public Optional<ObjectNode> role(String name, String role) {
            return Optional.ofNullable(this.roles.get(role)).map(ObjectNode::deepCopy);
        }

        @Override
        public void updateRole(String name, String role, ObjectNode representation) {
            this.roles.put(role, representation.deepCopy());
            this.writes.add("role " + role);
        }

        @Override
        public void createRole(String name, ObjectNode representation) {
            this.roles.put(representation.path("name").asString(), representation.deepCopy());
            this.writes.add("create role " + representation.path("name").asString());
        }
    }

    private FakeAdmin keycloak;

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text.replace('\'', '"'));
    }

    @BeforeEach
    void live() {
        this.keycloak = new FakeAdmin();
        this.keycloak.realm = json("{'realm':'admin','displayName':'graal','loginTheme':'graal','sslRequired':'all',"
                + "'smtpServer':{'password':'secret-alive'}}");
        this.keycloak.clients.put("graal-ui", json("{'id':'u-1','clientId':'graal-ui','publicClient':true,"
                + "'redirectUris':['https://app.old.test/*'],'webOrigins':['https://app.old.test'],'directAccessGrantsEnabled':true,"
                + "'attributes':{'pkce.code.challenge.method':'S256','addition-console':'kept'}}"));
        this.keycloak.clients.put("graal-seed", json("{'id':'s-1','clientId':'graal-seed','publicClient':false,"
                + "'secret':'live-secret-of-the-seed','serviceAccountsEnabled':true}"));
        this.keycloak.roles.put("platform-admin", json("{'id':'r-1','name':'platform-admin','description':'old'}"));
        this.keycloak.roles.put("role-added-by-hand", json("{'id':'r-2','name':'role-added-by-hand'}"));
    }

    private static JsonNode export(String redirect) {
        return json("{'realm':'admin','displayName':'graal — administration','loginTheme':'graal','sslRequired':'all',"
                + "'smtpServer':{'password':'${SMTP_PASSWORD}'},"
                + "'users':[{'username':'platform-admin','credentials':[{'type':'password','value':'${PLATFORM_ADMIN_PASSWORD}'}]}],"
                + "'roles':{'realm':[{'name':'platform-admin','description':'Platform administrator'},{'name':'audit'}]},"
                + "'clients':["
                + "{'clientId':'graal-ui','publicClient':true,'redirectUris':['" + redirect + "'],'webOrigins':['https://app.new.test'],"
                + "'directAccessGrantsEnabled':false,'attributes':{'pkce.code.challenge.method':'S256','post.logout.redirect.uris':'https://app.new.test/*'}},"
                + "{'clientId':'graal-seed','publicClient':false,'secret':'${GRAAL_SEED_CLIENT_SECRET}','serviceAccountsEnabled':true},"
                + "{'clientId':'graal-public-new','publicClient':true,'id':'impose','secret':'never','redirectUris':['https://x.test/*']},"
                + "{'clientId':'graal-confidential-new','publicClient':false,'secret':'${S}'}"
                + "]}");
    }

    @Test
    @DisplayName("a redirect URI changed in the export reaches the live realm; secrets, SMTP and attributes set by hand remain")
    void aRedirectUriChangeReachesTheLiveRealm() {
        List<String> changes = RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak);

        ObjectNode ui = this.keycloak.clients.get("graal-ui");
        assertThat(ui.get("redirectUris").toString()).isEqualTo("[\"https://app.new.test/*\"]");
        assertThat(ui.get("webOrigins").toString()).isEqualTo("[\"https://app.new.test\"]");
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isFalse();
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString()).isEqualTo("https://app.new.test/*");
        assertThat(ui.path("attributes").path("addition-console").asString()).as("attribute outside the export: kept").isEqualTo("kept");
        assertThat(this.keycloak.realm.path("displayName").asString()).isEqualTo("graal — administration");
        assertThat(this.keycloak.realm.path("smtpServer").path("password").asString()).as("SMTP never touched").isEqualTo("secret-alive");
        assertThat(this.keycloak.clients.get("graal-seed").path("secret").asString()).as("secret never touched").isEqualTo("live-secret-of-the-seed");
        assertThat(changes).contains("client graal-ui: redirectUris", "realm admin: displayName");
    }

    @Test
    @DisplayName("idempotent: a second round writes NOTHING")
    void secondPassWritesNothing() {
        RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak);
        this.keycloak.writes.clear();
        assertThat(RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("a list returned by Keycloak in ITS order is not a difference (languages, URIs) — measured on k3d")
    void listsAreComparedAsSets() {
        this.keycloak.realm.putArray("supportedLocales").add("en").add("fr");
        ObjectNode ui = this.keycloak.clients.get("graal-ui");
        ui.putArray("redirectUris").add("https://b.test/*").add("https://a.test/*");
        JsonNode export = json("{'realm':'admin','supportedLocales':['fr','en'],"
                + "'clients':[{'clientId':'graal-ui','publicClient':true,'redirectUris':['https://a.test/*','https://b.test/*']}]}");

        assertThat(RealmReconciler.reconcile(export, this.keycloak)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();

        JsonNode moved = json("{'realm':'admin','supportedLocales':['fr','en','de'],"
                + "'clients':[{'clientId':'graal-ui','publicClient':true,'redirectUris':['https://a.test/*']}]}");
        assertThat(RealmReconciler.reconcile(moved, this.keycloak))
                .containsExactly("realm admin: supportedLocales", "client graal-ui: redirectUris");
    }

    @Test
    @DisplayName("roles: created if missing, description aligned, never deleted")
    void rolesAreAddedNeverDeleted() {
        RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak);
        assertThat(this.keycloak.roles).containsKeys("platform-admin", "audit", "role-added-by-hand");
        assertThat(this.keycloak.roles.get("platform-admin").path("description").asString()).isEqualTo("Platform administrator");
        assertThat(this.keycloak.roles.get("platform-admin").path("id").asString()).isEqualTo("r-1");
    }

    @Test
    @DisplayName("absent client: PUBLIC created (without forced id or secret); CONFIDENTIAL never created here")
    void onlyMissingPublicClientsAreCreated() {
        RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak);
        assertThat(this.keycloak.clients).containsKey("graal-public-new").doesNotContainKey("graal-confidential-new");
        ObjectNode created = this.keycloak.clients.get("graal-public-new");
        assertThat(created.has("id")).isFalse();
        assertThat(created.has("secret")).isFalse();
    }

    @Test
    @DisplayName("a value that still carries a ${…} is never pushed")
    void placeholdersAreNeverPushed() {
        RealmReconciler.reconcile(export("${CONSOLE_URL}/*"), this.keycloak);
        assertThat(this.keycloak.clients.get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"https://app.old.test/*\"]");
    }

    @Test
    @DisplayName("the extra callbacks are added to the export on graal-ui, and the second round writes nothing (no flapping)")
    void extraRedirectUrisJoinTheExportWithoutFlapping() {
        List<String> extras = List.of("https://claude.ai/api/mcp/auth_callback");
        RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak, "graal-ui", extras);

        assertThat(this.keycloak.clients.get("graal-ui").get("redirectUris").toString())
                .contains("https://app.new.test/*").contains("https://claude.ai/api/mcp/auth_callback");

        this.keycloak.writes.clear();
        assertThat(RealmReconciler.reconcile(export("https://app.new.test/*"), this.keycloak, "graal-ui", extras)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }
}
