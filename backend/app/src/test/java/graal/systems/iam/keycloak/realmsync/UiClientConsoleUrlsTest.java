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
 * ADR 0128 (2026-12-17) : l'hôte applicatif passe de {@code app.graal.systems} à {@code data.diametral.com},
 * l'ancien devient un alias. Les realms des locataires créés AVANT ne connaissaient que l'ancien hôte : la
 * réconciliation leur ajoute, sur {@code graal-ui}, la redirection, l'origine web et le retour de déconnexion de
 * chaque URL de console — sans rien retirer (domaine personnalisé, rappels du connecteur MCP), sans rien créer,
 * et sans rien écrire au second tour.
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
        this.keycloak.realmNames = List.of("master", "diametral-677edaf8", "marque", "admin", "sans-ui", "joker", "confidentiel");
        this.keycloak.others.put("master", new LinkedHashMap<>(Map.of("graal-ui",
                json("{'id':'m','clientId':'graal-ui','publicClient':true,'redirectUris':['x']}"))));
        // Un locataire tel que le provisionnement le crée : l'ancien hôte, et le défaut `+` de Keycloak pour la déconnexion.
        this.keycloak.others.put("diametral-677edaf8", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'d-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':false,"
                        + "'redirectUris':['https://app.graal.systems/*','https://claude.ai/api/mcp/auth_callback'],"
                        + "'webOrigins':['https://app.graal.systems'],"
                        + "'attributes':{'pkce.code.challenge.method':'S256','post.logout.redirect.uris':'+'},'champInconnu':42}"))));
        // Un locataire à domaine personnalisé, avec une liste EXPLICITE de retours de déconnexion.
        this.keycloak.others.put("marque", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'k-1','clientId':'graal-ui','publicClient':true,"
                        + "'redirectUris':['https://app.graal.systems/*','https://data.client.example/*'],"
                        + "'webOrigins':['https://app.graal.systems','https://data.client.example'],"
                        + "'attributes':{'post.logout.redirect.uris':'https://app.graal.systems/*##https://data.client.example/*'}}"))));
        // Le realm de la plateforme, déjà conforme (l'export de deploy/keycloak nomme les deux hôtes).
        this.keycloak.others.put("admin", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'a-1','clientId':'graal-ui','publicClient':true,"
                        + "'redirectUris':['https://data.diametral.com/*','https://app.graal.systems/*'],"
                        + "'webOrigins':['https://data.diametral.com','https://app.graal.systems'],"
                        + "'attributes':{'post.logout.redirect.uris':'https://data.diametral.com/*##https://app.graal.systems/*'}}"))));
        this.keycloak.others.put("sans-ui", new LinkedHashMap<>());
        this.keycloak.others.put("joker", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'j-1','clientId':'graal-ui','publicClient':true,'redirectUris':['*'],'webOrigins':['*']}"))));
        this.keycloak.others.put("confidentiel", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'c-1','clientId':'graal-ui','publicClient':false,'redirectUris':['https://app.graal.systems/*']}"))));
    }

    @Test
    @DisplayName("un realm créé avant le changement d'hôte admet le nouvel hôte : redirection et origine, le reste du document intact")
    void anExistingTenantRealmAcceptsTheNewHost() {
        List<String> changes = UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        ObjectNode ui = this.keycloak.others.get("diametral-677edaf8").get("graal-ui");
        assertThat(set(ui.get("redirectUris"))).containsExactlyInAnyOrder("https://app.graal.systems/*",
                "https://claude.ai/api/mcp/auth_callback", "https://data.diametral.com/*");
        assertThat(set(ui.get("webOrigins"))).containsExactlyInAnyOrder("https://app.graal.systems", "https://data.diametral.com");
        // `+` suit déjà les redirections : pas touché.
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString()).isEqualTo("+");
        assertThat(ui.path("attributes").path("pkce.code.challenge.method").asString()).isEqualTo("S256");
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isFalse();
        assertThat(ui.get("champInconnu").asInt()).isEqualTo(42);
        assertThat(changes).anyMatch(c -> c.contains("diametral-677edaf8") && c.contains("+1 redirectUris") && c.contains("+1 webOrigins"));
    }

    @Test
    @DisplayName("une liste explicite de retours de déconnexion reçoit le nouvel hôte ; le domaine personnalisé reste partout")
    void explicitPostLogoutListsAndCustomDomainsAreKept() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        ObjectNode ui = this.keycloak.others.get("marque").get("graal-ui");
        assertThat(set(ui.get("redirectUris"))).containsExactlyInAnyOrder("https://app.graal.systems/*",
                "https://data.client.example/*", "https://data.diametral.com/*");
        assertThat(set(ui.get("webOrigins"))).containsExactlyInAnyOrder("https://app.graal.systems",
                "https://data.client.example", "https://data.diametral.com");
        assertThat(ui.path("attributes").path("post.logout.redirect.uris").asString())
                .isEqualTo("https://app.graal.systems/*##https://data.client.example/*##https://data.diametral.com/*");
    }

    @Test
    @DisplayName("idempotent : un realm conforme n'est pas écrit, et un second tour n'écrit rien")
    void secondPassWritesNothing() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("admin "));
        this.keycloak.writes.clear();

        assertThat(UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("ni master, ni realm sans graal-ui (rien créé), ni client ouvert à *, ni client confidentiel ; sans URL : aucun appel")
    void leavesTheRestAlone() {
        UiClientConsoleUrls.converge(this.keycloak, "graal-ui", CONSOLES);

        assertThat(this.keycloak.others.get("master").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"x\"]");
        assertThat(this.keycloak.others.get("sans-ui")).isEmpty();
        assertThat(this.keycloak.others.get("joker").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"*\"]");
        assertThat(this.keycloak.others.get("confidentiel").get("graal-ui").get("redirectUris").toString())
                .isEqualTo("[\"https://app.graal.systems/*\"]");
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("master") || w.startsWith("sans-ui")
                || w.startsWith("joker") || w.startsWith("confidentiel"));

        this.keycloak.writes.clear();
        assertThat(UiClientConsoleUrls.converge(this.keycloak, "graal-ui", List.of())).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("le CSV de keycloak.ui-redirect-uris : / ou /* final retiré, doublons et entrées qui ne sont pas des URL de console écartés")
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
    @DisplayName("KeycloakRealmSync lit keycloak.ui-redirect-uris et converge les realms des locataires à chaque tour (export absent compris)")
    void theSyncLoopReadsTheConsoleUrls(@TempDir Path dir) throws Exception {
        ObjectProvider<LeaderElection> election = Mockito.mock(ObjectProvider.class);
        Mockito.when(election.getIfAvailable(Mockito.any())).thenReturn(LeaderElection.ALWAYS);
        KeycloakRealmSync sync = new KeycloakRealmSync(Mockito.mock(ObjectProvider.class), election,
                dir.resolve("absent.json").toString(), Duration.ofMinutes(2), "http://keycloak.invalid", "graal-ui", "",
                "https://data.diametral.com,https://app.graal.systems");

        List<String> changes = sync.syncOnce(this.keycloak);

        assertThat(changes).anyMatch(c -> c.startsWith("realm diametral-677edaf8 : client graal-ui"))
                .anyMatch(c -> c.startsWith("realm marque : client graal-ui"));
        assertThat(set(this.keycloak.others.get("diametral-677edaf8").get("graal-ui").get("redirectUris")))
                .contains("https://data.diametral.com/*");
        assertThat(sync.syncOnce(this.keycloak)).isEmpty();
    }

    @Test
    @DisplayName("la boucle de KeycloakRealmSync converge les realms des locataires, et l'export du realm admin ne retire plus le nouvel hôte")
    void theReconcilerAndTheConvergenceAgree() {
        // L'export de deploy/keycloak ne nomme encore QUE l'ancien hôte (chart Keycloak synchronisé après celui de graal).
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
        assertThat(RealmReconciler.reconcile(export, platform, "graal-ui", List.of(), CONSOLES)).as("pas de va-et-vient").isEmpty();
        assertThat(platform.writes).isEmpty();
    }
}
