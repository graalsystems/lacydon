// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.secret.external;

import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.SecretStoreConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le coffre HashiCorp Vault KV v2 (ADR 0095) contre un VRAI Vault ({@code hashicorp/vault:1.20.4}, mode dev,
 * Testcontainers) : jeton, AppRole, refus nommés, valeur absente, coffre injoignable, garde de destination.
 *
 * <p>Le Vault de test est sur la boucle locale, que la garde de destination refuse toujours : le test donne à
 * l'adaptateur un résolveur qui rend une adresse publique (la connexion, elle, suit le vrai DNS). La garde elle-même
 * est prouvée par {@link #theDestinationPolicyRefusesTheLoopback()}.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class HashiCorpVaultSecretStoreAdapterTest {

    static final String ROOT = "jeton-racine-de-test";
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final DestinationPolicy.Resolver PUBLIC = host -> new InetAddress[]{InetAddress.getByName("203.0.113.10")};

    static GenericContainer<?> vault;
    static String address;
    static String roleId;
    static String secretId;
    static String readOnlyToken;

    final HashiCorpVaultSecretStoreAdapter adapter = new HashiCorpVaultSecretStoreAdapter(DestinationPolicy.STRICT, PUBLIC, true);

    @BeforeAll
    static void start() throws Exception {
        vault = new GenericContainer<>(DockerImageName.parse("hashicorp/vault:1.20.4"))
                .withEnv("VAULT_DEV_ROOT_TOKEN_ID", ROOT)
                .withEnv("SKIP_SETCAP", "true")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200));
        vault.start();
        address = "http://" + host() + ":" + vault.getMappedPort(8200);
        // AppRole : une politique limitée à secret/graal/*, un rôle, son role_id et un secret_id
        api("POST", "/v1/sys/auth/approle", "{\"type\":\"approle\"}");
        api("PUT", "/v1/sys/policies/acl/graal", JSON.writeValueAsString(Map.of("policy",
                "path \"secret/data/graal/*\" { capabilities = [\"create\", \"read\", \"update\"] }\n"
                        + "path \"secret/metadata/graal/*\" { capabilities = [\"delete\"] }")));
        api("PUT", "/v1/sys/policies/acl/lecture", JSON.writeValueAsString(Map.of("policy",
                "path \"secret/data/graal/*\" { capabilities = [\"read\"] }")));
        api("POST", "/v1/auth/approle/role/graal", "{\"token_policies\":\"graal\",\"token_ttl\":\"1h\"}");
        roleId = JSON.readTree(api("GET", "/v1/auth/approle/role/graal/role-id", null)).path("data").path("role_id").asString();
        secretId = JSON.readTree(api("POST", "/v1/auth/approle/role/graal/secret-id", "{}")).path("data").path("secret_id").asString();
        readOnlyToken = JSON.readTree(api("POST", "/v1/auth/token/create", "{\"policies\":[\"lecture\"],\"ttl\":\"1h\"}"))
                .path("auth").path("client_token").asString();
    }

    @AfterAll
    static void stop() {
        if (vault != null) {
            vault.stop();
        }
    }

    /** Docker Desktop publie les ports sur 127.0.0.1 seulement : « localhost » peut se résoudre en ::1. */
    static String host() {
        return "localhost".equals(vault.getHost()) ? "127.0.0.1" : vault.getHost();
    }

    static String api(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(address + path)).header("X-Vault-Token", ROOT);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(method + " " + path + " : " + r.body()).isBetween(200, 299);
        return r.body();
    }

    static SecretStoreConnection token(String token) {
        return new SecretStoreConnection("hashicorp-vault", "locataire-a", Map.of("address", address), Map.of("token", token));
    }

    static SecretStoreConnection approle(String role, String secret) {
        return new SecretStoreConnection("hashicorp-vault", "locataire-a",
                Map.of("address", address, "auth", "approle", "role_id", role), Map.of("secret_id", secret));
    }

    static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    @Test
    @DisplayName("jeton : écrire, relire, remplacer, supprimer — la référence est <path_prefix>/<locataire>/<id>")
    void tokenRoundTrip() {
        SecretStoreConnection c = token(ROOT);
        adapter.validate(c);
        String ref = adapter.write(c, "secret-1", "valeur-1").block();
        assertThat(ref).isEqualTo("graal/locataire-a/secret-1");
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-1");
        adapter.write(c, "secret-1", "valeur-2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-2");
        adapter.delete(c, ref).block();
        assertThatThrownBy(() -> adapter.read(c, ref).block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_VALUE_MISSING"));
        adapter.delete(c, ref).block(); // déjà absente : pas une erreur
    }

    @Test
    @DisplayName("AppRole : connexion par role_id et secret_id, jeton gardé, politique limitée à secret/graal/*")
    void approleRoundTrip() {
        SecretStoreConnection c = approle(roleId, secretId);
        adapter.validate(c);
        adapter.check(c).block();
        String ref = adapter.write(c, "secret-2", "par-approle").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("par-approle");
        adapter.delete(c, ref).block();
    }

    @Test
    @DisplayName("refus nommés : mauvais jeton, mauvais secret_id, droit de lecture seul → SECRET_STORE_DENIED (502)")
    void deniedIsNamed() {
        assertThatThrownBy(() -> adapter.write(token("jeton-faux"), "x", "y").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"))
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .hasMessageNotContaining("jeton-faux");
        assertThatThrownBy(() -> adapter.check(approle(roleId, "00000000-0000-0000-0000-000000000000")).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"));
        assertThatThrownBy(() -> adapter.write(token(readOnlyToken), "x", "y").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"));
    }

    @Test
    @DisplayName("coffre injoignable (port fermé) → SECRET_STORE_UNAVAILABLE (502), jamais un 500")
    void unreachableIsNamed() {
        SecretStoreConnection c = new SecretStoreConnection("hashicorp-vault", "locataire-a",
                Map.of("address", "http://" + host() + ":1"), Map.of("token", ROOT));
        assertThatThrownBy(() -> adapter.read(c, "graal/locataire-a/x").block())
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
    }

    @Test
    @DisplayName("un namespace et un préfixe choisis ; une référence forgée (« .. ») est refusée sans appel")
    void prefixAndForgedReference() {
        Map<String, String> params = new HashMap<>(Map.of("address", address, "path_prefix", "equipe/donnees"));
        SecretStoreConnection c = new SecretStoreConnection("hashicorp-vault", "locataire-a", params, Map.of("token", ROOT));
        String ref = adapter.write(c, "s", "v").block();
        assertThat(ref).isEqualTo("equipe/donnees/locataire-a/s");
        assertThat(adapter.read(c, ref).block()).isEqualTo("v");
        assertThatThrownBy(() -> adapter.read(c, "graal/../sys/policy").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"));
    }

    @Test
    @DisplayName("validation sans réseau : https exigé, paramètre inconnu, identifiant manquant")
    void validation() {
        HashiCorpVaultSecretStoreAdapter production = new HashiCorpVaultSecretStoreAdapter("");
        assertThatThrownBy(() -> production.validate(token(ROOT)))
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID")).hasMessageContaining("https");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t",
                Map.of("address", address, "adresse", "x"), Map.of("token", ROOT))))
                .hasMessageContaining("unknown parameter adresse");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t", Map.of("address", address), Map.of())))
                .hasMessageContaining("credential token");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t",
                Map.of("address", "https://user@vault.example/v1"), Map.of("token", ROOT))))
                .hasMessageContaining("without path");
        assertThat(adapter.storeIdentity()).containsExactly("address", "mount", "namespace");
        assertThat(adapter.usesAmbientIdentity(token(ROOT))).isFalse();
    }

    @Test
    @DisplayName("garde de destination : la boucle locale est refusée à l'appel (400 SECRET_STORE_INVALID), sans requête")
    void theDestinationPolicyRefusesTheLoopback() {
        HashiCorpVaultSecretStoreAdapter production = new HashiCorpVaultSecretStoreAdapter(DestinationPolicy.of("10.0.0.0/8"), DestinationPolicy.DNS, false);
        SecretStoreConnection c = new SecretStoreConnection("hashicorp-vault", "t", Map.of("address", "https://localhost:8200"), Map.of("token", ROOT));
        production.validate(c);
        assertThatThrownBy(() -> production.read(c, "graal/t/x").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"))
                .hasMessageContaining("destination policy");
        assertThat(List.of(c.toString())).noneMatch(s -> s.contains(ROOT));
    }
}
