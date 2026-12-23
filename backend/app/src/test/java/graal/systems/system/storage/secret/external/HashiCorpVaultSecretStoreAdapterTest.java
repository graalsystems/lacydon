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
 * The HashiCorp Vault KV v2 store (ADR 0095) against a REAL Vault ({@code hashicorp/vault:1.20.4}, dev mode,
 * Testcontainers): token, AppRole, explicit refusals, absent value, unreachable vault, destination guard.
 *
 * <p>The test Vault is on the loopback, which the destination guard always refuses: the test gives
 * the adapter a resolver that returns a public address (the connection itself follows the real DNS). The guard itself
 * is proven by {@link #theDestinationPolicyRefusesTheLoopback()}.</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class HashiCorpVaultSecretStoreAdapterTest {

    static final String ROOT = "test-root-token";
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
        // AppRole: a policy limited to secret/graal/*, a role, its role_id and a secret_id
        api("POST", "/v1/sys/auth/approle", "{\"type\":\"approle\"}");
        api("PUT", "/v1/sys/policies/acl/graal", JSON.writeValueAsString(Map.of("policy",
                "path \"secret/data/graal/*\" { capabilities = [\"create\", \"read\", \"update\"] }\n"
                        + "path \"secret/metadata/graal/*\" { capabilities = [\"delete\"] }")));
        api("PUT", "/v1/sys/policies/acl/read", JSON.writeValueAsString(Map.of("policy",
                "path \"secret/data/graal/*\" { capabilities = [\"read\"] }")));
        api("POST", "/v1/auth/approle/role/graal", "{\"token_policies\":\"graal\",\"token_ttl\":\"1h\"}");
        roleId = JSON.readTree(api("GET", "/v1/auth/approle/role/graal/role-id", null)).path("data").path("role_id").asString();
        secretId = JSON.readTree(api("POST", "/v1/auth/approle/role/graal/secret-id", "{}")).path("data").path("secret_id").asString();
        readOnlyToken = JSON.readTree(api("POST", "/v1/auth/token/create", "{\"policies\":[\"read\"],\"ttl\":\"1h\"}"))
                .path("auth").path("client_token").asString();
    }

    @AfterAll
    static void stop() {
        if (vault != null) {
            vault.stop();
        }
    }

    /** Docker Desktop publishes ports on 127.0.0.1 only: "localhost" may resolve to ::1. */
    static String host() {
        return "localhost".equals(vault.getHost()) ? "127.0.0.1" : vault.getHost();
    }

    static String api(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(address + path)).header("X-Vault-Token", ROOT);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(method + " " + path + ": " + r.body()).isBetween(200, 299);
        return r.body();
    }

    static SecretStoreConnection token(String token) {
        return new SecretStoreConnection("hashicorp-vault", "tenant-a", Map.of("address", address), Map.of("token", token));
    }

    static SecretStoreConnection approle(String role, String secret) {
        return new SecretStoreConnection("hashicorp-vault", "tenant-a",
                Map.of("address", address, "auth", "approle", "role_id", role), Map.of("secret_id", secret));
    }

    static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    @Test
    @DisplayName("token: write, read back, replace, delete — the reference is <path_prefix>/<tenant>/<id>")
    void tokenRoundTrip() {
        SecretStoreConnection c = token(ROOT);
        adapter.validate(c);
        String ref = adapter.write(c, "secret-1", "value-1").block();
        assertThat(ref).isEqualTo("graal/tenant-a/secret-1");
        assertThat(adapter.read(c, ref).block()).isEqualTo("value-1");
        adapter.write(c, "secret-1", "value-2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("value-2");
        adapter.delete(c, ref).block();
        assertThatThrownBy(() -> adapter.read(c, ref).block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_VALUE_MISSING"));
        adapter.delete(c, ref).block(); // already absent: not an error
    }

    @Test
    @DisplayName("AppRole: login by role_id and secret_id, token kept, policy limited to secret/graal/*")
    void approleRoundTrip() {
        SecretStoreConnection c = approle(roleId, secretId);
        adapter.validate(c);
        adapter.check(c).block();
        String ref = adapter.write(c, "secret-2", "by-approle").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("by-approle");
        adapter.delete(c, ref).block();
    }

    @Test
    @DisplayName("explicit refusals: wrong token, wrong secret_id, read-only permission → SECRET_STORE_DENIED (502)")
    void deniedIsNamed() {
        assertThatThrownBy(() -> adapter.write(token("token-faux"), "x", "y").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"))
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .hasMessageNotContaining("token-faux");
        assertThatThrownBy(() -> adapter.check(approle(roleId, "00000000-0000-0000-0000-000000000000")).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"));
        assertThatThrownBy(() -> adapter.write(token(readOnlyToken), "x", "y").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"));
    }

    @Test
    @DisplayName("unreachable vault (closed port) → SECRET_STORE_UNAVAILABLE (502), never a 500")
    void unreachableIsNamed() {
        SecretStoreConnection c = new SecretStoreConnection("hashicorp-vault", "tenant-a",
                Map.of("address", "http://" + host() + ":1"), Map.of("token", ROOT));
        assertThatThrownBy(() -> adapter.read(c, "graal/tenant-a/x").block())
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
    }

    @Test
    @DisplayName("a chosen namespace and prefix; a forged reference ('..') is refused without a call")
    void prefixAndForgedReference() {
        Map<String, String> params = new HashMap<>(Map.of("address", address, "path_prefix", "team/data"));
        SecretStoreConnection c = new SecretStoreConnection("hashicorp-vault", "tenant-a", params, Map.of("token", ROOT));
        String ref = adapter.write(c, "s", "v").block();
        assertThat(ref).isEqualTo("team/data/tenant-a/s");
        assertThat(adapter.read(c, ref).block()).isEqualTo("v");
        assertThatThrownBy(() -> adapter.read(c, "graal/../sys/policy").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"));
    }

    @Test
    @DisplayName("validation without network: https required, unknown parameter, missing credential")
    void validation() {
        HashiCorpVaultSecretStoreAdapter production = new HashiCorpVaultSecretStoreAdapter("");
        assertThatThrownBy(() -> production.validate(token(ROOT)))
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID")).hasMessageContaining("https");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t",
                Map.of("address", address, "adress", "x"), Map.of("token", ROOT))))
                .hasMessageContaining("unknown parameter adress");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t", Map.of("address", address), Map.of())))
                .hasMessageContaining("credential token");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("hashicorp-vault", "t",
                Map.of("address", "https://user@vault.example/v1"), Map.of("token", ROOT))))
                .hasMessageContaining("without path");
        assertThat(adapter.storeIdentity()).containsExactly("address", "mount", "namespace");
        assertThat(adapter.usesAmbientIdentity(token(ROOT))).isFalse();
    }

    @Test
    @DisplayName("destination guard: loopback is refused at call time (400 SECRET_STORE_INVALID), without a request")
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
