// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak.realmsync;

import graal.systems.iam.keycloak.realmsync.RealmReconcilerTest.FakeAdmin;
import graal.systems.jdbc.cluster.LeaderElection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0128 (2026-12-17): the application host moves from {@code app.graal.systems} to {@code data.diametral.com},
 * the old one becomes an alias. The realms of tenants created BEFORE knew only the old host:
 * reconciliation adds to them, on {@code graal-ui}, the redirect, web origin and logout return of
 * each console URL — removing nothing (custom domain, MCP connector callbacks), creating nothing,
 * and writing nothing on the second round.
 */
class UiClientConsoleUrlsTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final List<String> CONSOLES = List.of("https://data.diametral.com", "https://app.graal.systems");

    private FakeAdmin keycloak;

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text.replace('\'', '"'));
    }

    private static Set<String> set(JsonNode array) {
        Set<String> set = new TreeSet<>();
        array.forEach(n -> set.add(n.asString()));
        return set;
    }

    @BeforeEach
    void live() {
        this.keycloak = new FakeAdmin();
        this.keycloak.realmNames = List.of("master", "diametral-677edaf8", "brand", "admin", "without-ui", "joker", "confidential");
        this.keycloak.others.put("master", new LinkedHashMap<>(Map.of("graal-ui",
                json("{'id':'m','clientId':'graal-ui','publicClient':true,'redirectUris':['x']}"))));
        // A tenant as provisioning creates it: the old host, and Keycloak's default `+` for logout.
        this.keycloak.others.put("diametral-677edaf8", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'d-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':false,"
                        + "'redirectUris':['https://app.graal.systems/*','https://claude.ai/api/mcp/auth_callback'],"
                        + "'webOrigins':['https://app.graal.systems'],"
                        + "'attributes':{'pkce.code.challenge.method':'S256','post.logout.redirect.uris':'+'},'fieldUnknown':42}"))));
        // A tenant with a custom domain, with an EXPLICIT list of logout returns.
        this.keycloak.others.put("brand", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'k-1','clientId':'graal-ui','publicClient':true,"
                        + "'redirectUris':['https://app.graal.systems/*','https://data.client.example/*'],"
                        + "'webOrigins':['https://app.graal.systems','https://data.client.example'],"
                        + "'attributes':{'post.logout.redirect.uris':'https://app.graal.systems/*##https://data.client.example/*'}}"))));
        // The platform realm, already compliant (the export of deploy/keycloak names both hosts).
        this.keycloak.others.put("admin", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'a-1','clientId':'graal-ui','publicClient':true,"
                        + "'redirectUris':['https://data.diametral.com/*','https://app.graal.systems/*'],"
                        + "'webOrigins':['https://data.diametral.com','https://app.graal.systems'],"
                        + "'attributes':{'post.logout.redirect.uris':'https://data.diametral.com/*##https://app.graal.systems/*'}}"))));
        this.keycloak.others.put("without-ui", new LinkedHashMap<>());
        this.keycloak.others.put("joker", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'j-1','clientId':'graal-ui','publicClient':true,'redirectUris':['*'],'webOrigins':['*']}"))));
        this.keycloak.others.put("confidential", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'c-1','clientId':'graal-ui','publicClient':false,'redirectUris':['https://app.graal.systems/*']}"))));
    }

    @Test
    @DisplayName("a realm created before the host change admits the new host: redirect and origin, the rest of the document intact")
    void anExistingTenantRealmAcceptsTheNewHost() {
        List<String> changes = UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        ObjectNode ui = this.keycloak.others.get("diametral-677edaf8").get("graal-ui");
        assertThat(set(ui.get("redirectUris"))).containsExactlyInAnyOrder("https://app.graal.systems/*",
                "https://claude.ai/api/mcp/auth_callback", "https://data.diametral.com/*");
        assertThat(set(ui.get("webOrigins"))).containsExactlyInAnyOrder("https://app.graal.systems", "https://data.diametral.com");
        // `+` already follows the redirects: not touched.
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString()).isEqualTo("+");
        assertThat(ui.path("attributes").path("pkce.code.challenge.method").asString()).isEqualTo("S256");
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isFalse();
        assertThat(ui.get("fieldUnknown").asInt()).isEqualTo(42);
        assertThat(changes).anyMatch(c -> c.contains("diametral-677edaf8") && c.contains("+1 redirectUris") && c.contains("+1 webOrigins"));
    }

    @Test
    @DisplayName("an explicit list of logout return URLs receives the new host; the custom domain remains everywhere")
    void explicitPostLogoutListsAndCustomDomainsAreKept() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        ObjectNode ui = this.keycloak.others.get("brand").get("graal-ui");
        assertThat(set(ui.get("redirectUris"))).containsExactlyInAnyOrder("https://app.graal.systems/*",
                "https://data.client.example/*", "https://data.diametral.com/*");
        assertThat(set(ui.get("webOrigins"))).containsExactlyInAnyOrder("https://app.graal.systems",
                "https://data.client.example", "https://data.diametral.com");
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString())
                .isEqualTo("https://app.graal.systems/*##https://data.client.example/*##https://data.diametral.com/*");
    }

    @Test
    @DisplayName("idempotent: a compliant realm is not written, and a second round writes nothing")
    void secondPassWritesNothing() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("admin "));
        this.keycloak.writes.clear();

        assertThat(UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("neither master, nor a realm without graal-ui (nothing created), nor a client open to *, nor a confidential client; without a URL: no call")
    void leavesTheRestAlone() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        assertThat(this.keycloak.others.get("master").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"x\"]");
        assertThat(this.keycloak.others.get("without-ui")).isEmpty();
        assertThat(this.keycloak.others.get("joker").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"*\"]");
        assertThat(this.keycloak.others.get("confidential").get("graal-ui").get("redirectUris").toString())
                .isEqualTo("[\"https://app.graal.systems/*\"]");
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("master") || w.startsWith("without-ui")
                || w.startsWith("joker") || w.startsWith("confidential"));

        this.keycloak.writes.clear();
        assertThat(UiClientConsoleUrls.converge(this.keycloak, "graal-ui", List.of())).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("the CSV of keycloak.ui-redirect-uris: trailing / or /* removed, duplicates and entries that are not console URLs discarded")
    void parsesTheConsoleUrls() {
        assertThat(UiClientConsoleUrls.parse(" https://data.diametral.com/ , https://app.graal.systems/*,https://data.diametral.com,"
                + "ftp://x.example,https://*.example.com,,http://localhost:5173"))
                .containsExactly("https://data.diametral.com", "https://app.graal.systems", "http://localhost:5173");
        assertThat(UiClientConsoleUrls.parse("")).isEmpty();
        assertThat(UiClientConsoleUrls.parse(null)).isEmpty();
        assertThat(UiClientConsoleUrls.origin("https://Data.Diametral.com:8443/console")).contains("https://data.diametral.com:8443");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("KeycloakRealmSync reads keycloak.ui-redirect-uris and converges the tenant realms on every round (absent export included)")
    void theSyncLoopReadsTheConsoleUrls(@TempDir Path dir) throws Exception {
        ObjectProvider<LeaderElection> election = Mockito.mock(ObjectProvider.class);
        Mockito.when(election.getIfAvailable(Mockito.any())).thenReturn(LeaderElection.ALWAYS);
        KeycloakRealmSync sync = new KeycloakRealmSync(Mockito.mock(ObjectProvider.class), election,
                dir.resolve("absent.json").toString(), Duration.ofMinutes(2), "http://keycloak.invalid", "graal-ui", "",
                "https://data.diametral.com,https://app.graal.systems");

        List<String> changes = sync.syncOnce(this.keycloak);

        assertThat(changes).anyMatch(c -> c.startsWith("realm diametral-677edaf8: client graal-ui"))
                .anyMatch(c -> c.startsWith("realm brand: client graal-ui"));
        assertThat(set(this.keycloak.others.get("diametral-677edaf8").get("graal-ui").get("redirectUris")))
                .contains("https://data.diametral.com/*");
        assertThat(sync.syncOnce(this.keycloak)).isEmpty();
    }

    @Test
    @DisplayName("the KeycloakRealmSync loop converges the tenant realms, and the export of the admin realm no longer removes the new host")
    void theReconcilerAndTheConvergenceAgree() {
        // The export of deploy/keycloak still names ONLY the old host (Keycloak chart synced after graal's).
        JsonNode export = json("{'realm':'admin','clients':[{'clientId':'graal-ui','publicClient':true,"
                + "'redirectUris':['https://app.graal.systems/*'],'webOrigins':['https://app.graal.systems'],"
                + "'attributes':{'post.logout.redirect.uris':'https://app.graal.systems/*'}}]}");
        FakeAdmin platform = new FakeAdmin();
        platform.realm = json("{'realm':'admin'}");
        platform.clients.put("graal-ui", json("{'id':'a-1','clientId':'graal-ui','publicClient':true,"
                + "'redirectUris':['https://app.graal.systems/*'],'webOrigins':['https://app.graal.systems'],"
                + "'attributes':{'post.logout.redirect.uris':'https://app.graal.systems/*'}}"));

        RealmReconciler.reconcile(export, platform, "graal-ui", List.of(), CONSOLES);
        ObjectNode ui = platform.clients.get("graal-ui");
        assertThat(set(ui.get("redirectUris"))).containsExactlyInAnyOrder("https://app.graal.systems/*", "https://data.diametral.com/*");
        assertThat(set(ui.get("webOrigins"))).containsExactlyInAnyOrder("https://app.graal.systems", "https://data.diametral.com");
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString())
                .isEqualTo("https://app.graal.systems/*##https://data.diametral.com/*");

        platform.writes.clear();
        assertThat(RealmReconciler.reconcile(export, platform, "graal-ui", List.of(), CONSOLES)).as("no back and forth").isEmpty();
        assertThat(platform.writes).isEmpty();
    }
}
