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
 * The claude.ai connector callbacks on the public {@code graal-ui} client of tenant realms: additive,
 * idempotent, and WITHOUT touching {@code directAccessGrantsEnabled} (scripts and demo smoke, client360).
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
        this.keycloak.realmNames = List.of("master", "client360", "demo", "without-ui", "joker");
        this.keycloak.others.put("master", new LinkedHashMap<>(Map.of("graal-ui",
                json("{'id':'m','clientId':'graal-ui','publicClient':true,'redirectUris':['x']}"))));
        this.keycloak.others.put("client360", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'i-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':true,"
                        + "'redirectUris':['https://app.dev.graal.systems/*'],'webOrigins':['https://app.dev.graal.systems'],"
                        + "'attributes':{'pkce.code.challenge.method':'S256'},'fieldUnknown':42}"))));
        this.keycloak.others.put("demo", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'d-1','clientId':'graal-ui','publicClient':true,'directAccessGrantsEnabled':true,"
                        + "'redirectUris':['https://app.dev.graal.systems/*','https://claude.ai/api/mcp/auth_callback']}"))));
        this.keycloak.others.put("without-ui", new LinkedHashMap<>());
        this.keycloak.others.put("joker", new LinkedHashMap<>(Map.of("graal-ui", json(
                "{'id':'j-1','clientId':'graal-ui','publicClient':true,'redirectUris':['*']}"))));
    }

    @Test
    @DisplayName("adds the callbacks, keeps directAccessGrantsEnabled and all the rest of the document, removes nothing")
    void addsOnlyRedirectUris() {
        List<String> changes = UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        ObjectNode ui = this.keycloak.others.get("client360").get("graal-ui");
        assertThat(ui.get("redirectUris").toString()).isEqualTo(ALL_THREE);
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isTrue();
        assertThat(ui.get("webOrigins").toString()).isEqualTo("[\"https://app.dev.graal.systems\"]");
        assertThat(ui.get("fieldUnknown").asInt()).isEqualTo(42);
        assertThat(ui.path("attributes").path("pkce.code.challenge.method").asString()).isEqualTo("S256");
        assertThat(changes).hasSize(2).anyMatch(c -> c.contains("client360")).anyMatch(c -> c.contains("demo"));
    }

    @Test
    @DisplayName("completes only what is missing: the demo realm already had the claude.ai callback")
    void onlyTheMissingOnes() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        ObjectNode ui = this.keycloak.others.get("demo").get("graal-ui");
        assertThat(ui.get("redirectUris").toString()).isEqualTo(
                "[\"https://app.dev.graal.systems/*\",\"https://claude.ai/api/mcp/auth_callback\",\"https://claude.com/api/mcp/auth_callback\"]");
        assertThat(ui.get("directAccessGrantsEnabled").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("idempotent: a second round writes nothing")
    void secondPassWritesNothing() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);
        this.keycloak.writes.clear();

        assertThat(UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS)).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("neither master, nor a realm without graal-ui (nothing created), nor a client already open to *; without callbacks: no call")
    void leavesTheRestAlone() {
        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        assertThat(this.keycloak.others.get("master").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"x\"]");
        assertThat(this.keycloak.others.get("without-ui")).isEmpty();
        assertThat(this.keycloak.others.get("joker").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"*\"]");
        assertThat(this.keycloak.writes).noneMatch(w -> w.startsWith("master") || w.startsWith("without-ui") || w.startsWith("joker"));

        this.keycloak.writes.clear();
        assertThat(UiClientRedirects.extend(this.keycloak, "graal-ui", List.of())).isEmpty();
        assertThat(this.keycloak.writes).isEmpty();
    }

    @Test
    @DisplayName("a confidential client of the same name is not touched")
    void confidentialClientsAreIgnored() {
        this.keycloak.others.get("client360").put("graal-ui",
                json("{'id':'c','clientId':'graal-ui','publicClient':false,'redirectUris':['a']}"));

        UiClientRedirects.extend(this.keycloak, "graal-ui", EXTRAS);

        assertThat(this.keycloak.others.get("client360").get("graal-ui").get("redirectUris").toString()).isEqualTo("[\"a\"]");
    }
}
