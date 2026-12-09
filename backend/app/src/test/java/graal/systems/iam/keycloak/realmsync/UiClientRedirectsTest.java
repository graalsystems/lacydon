// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.keycloak.realmsync;

import graal.systems.iam.keycloak.realmsync.RealmReconcilerTest.FakeAdmin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les rappels du connecteur claude.ai sur le client public {@code graal-ui} des realms de tenant : additif,
 * idempotent, et SANS toucher à {@code directAccessGrantsEnabled} (scripts et smoke de démo, client360).
 */
class UiClientRedirectsTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final List<String> EXTRAS = List.of("https://claude.ai/api/mcp/auth_callback",
            "https://claude.com/api/mcp/auth_callback");
    private static final String ALL_THREE = "[\"https://app.dev.graal.systems/*\",\"https://claude.ai/api/mcp/auth_callback\","
            + "\"https://claude.com/api/mcp/auth_callback\"]";

    private FakeAdmin keycloak;

    private static ObjectNode json(String text) {
        return (ObjectNode) JSON.readTree(text.replace('\'', '"'));
    }

    @BeforeEach
    void live() {
        this.keycloak = new FakeAdmin();
        this.keycloak.realmNames = List.of("master", "client360", "demo", "sans-ui", "joker");
        this.keycloak.others.put("master", new LinkedHashMap<>(Map.of("graal-ui",
                json("{'id':'m','clientId':'graal-ui','publicClient':true,'redirectUris':['x']}"))));
        this.keycloak.others.put("client360", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'i-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':true,"
                        + "'redirectUris':['https://app.dev.graal.systems/*'],'webOrigins':['https://app.dev.graal.systems'],"
                        + "'attributes':{'pkce.code.challenge.method':'S256'},'champInconnu':42}"))));
        this.keycloak.others.put("demo", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'d-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':true,"
                        + "'redirectUris':['https://app.dev.graal.systems/*','https://claude.ai/api/mcp/auth_callback']}"))));
        this.keycloak.others.put("sans-ui", new LinkedHashMap<>());
        this.keycloak.others.put("joker", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'j-1','clientId':'graal-ui','publicClient':true,'redirectUris':['*']}"))));
    }

    @Test
    @DisplayName("ajoute les rappels, garde directAccessGrantsEnabled et tout le reste du document, ne retire rien")
    void addsOnlyRedirectUris() {
        List<String> changes = UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        ObjectNode ui = this.keycloak.others.get("client360").get("graal-ui");
        assertThat(ui.get("redirectUris").toString()).isEqualTo(ALL_THREE);
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isTrue();
        assertThat(ui.get("webOrigins").toString()).isEqualTo("[\"https://app.dev.graal.systems\"]");
        assertThat(ui.get("champInconnu").asInt()).isEqualTo(42);
        assertThat(ui.path("attributes").path("pkce.code.challenge.method").asString()).isEqualTo("S256");
        assertThat(changes).hasSize(2).anyMatch(c -> c.contains("client360")).anyMatch(c -> c.contains("demo"));
    }

    @Test
    @DisplayName("ne complète que ce qui manque : le realm de démo avait déjà le rappel de claude.ai")
    void onlyTheMissingOnes() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        ObjectNode ui = this.keycloak.others.get("demo").get("graal-ui");
        assertThat(ui.get("redirectUris").toString()).isEqualTo(
                "[\"https://app.dev.graal.systems/*\",\"https://claude.ai/api/mcp/auth_callback\",\"https://claude.com/api/mcp/auth_callback\"]");
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("idempotent : un second tour n'écrit rien")
    void secondPassWritesNothing() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);
        this.keycloak.writes.clear();

        assertThat(UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("ni master, ni realm sans graal-ui (rien créé), ni client déjà ouvert à * ; sans rappels : aucun appel")
    void leavesTheRestAlone() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        assertThat(this.keycloak.others.get("master").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"x\"]");
        assertThat(this.keycloak.others.get("sans-ui")).isEmpty();
        assertThat(this.keycloak.others.get("joker").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"*\"]");
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("master") || w.startsWith("sans-ui") || w.startsWith("joker"));

        this.keycloak.writes.clear();
        assertThat(UiClientRedirects.extend(this.keycloak, "graal-ui", List.of())).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("un client confidentiel homonyme n'est pas touché")
    void confidentialClientsAreIgnored() {
        this.keycloak.others.get("client360").put("graal-ui",
                json("{'id':'c','clientId':'graal-ui','publicClient':false,'redirectUris':['a']}"));

        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        assertThat(this.keycloak.others.get("client360").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"a\"]");
    }
}
