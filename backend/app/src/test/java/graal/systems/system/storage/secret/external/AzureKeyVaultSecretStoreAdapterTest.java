// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.secret.external;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpMethod;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.FixedDelayOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.identity.AzureAuthorityHosts;
import com.azure.security.keyvault.secrets.SecretAsyncClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import graal.systems.core.BadGatewayException;
import graal.systems.core.InternalException;
import graal.systems.system.SecretStoreConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.net.ConnectException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Azure Key Vault (ADR 0095) par le VRAI SDK ({@code SecretAsyncClient}) contre un DOUBLE du service : un client HTTP
 * qui répond comme Key Vault (défi d'authentification 401, secrets, suppression douce, restauration) et une identité
 * qui rend un jeton de test. La preuve contre un vrai coffre est {@code AzureKeyVaultSecretStoreLiveTest}.
 */
class AzureKeyVaultSecretStoreAdapterTest {

    static final String VAULT = "https://graal-test-kv.vault.azure.net";
    static final String TENANT_ID = "3b72b1c7-aea9-48a5-a5c3-000000000000";
    static final String CLIENT_ID = "85193b3e-a345-439d-a0db-000000000000";
    static final JsonMapper JSON = JsonMapper.builder().build();

    /** Le faux Key Vault : secrets vivants, secrets supprimés (rétention), statut forcé, requêtes vues. */
    static final class FakeKeyVault implements HttpClient {
        final Map<String, String> secrets = new ConcurrentHashMap<>();
        final Map<String, String> deleted = new ConcurrentHashMap<>();
        final List<String> requests = new ArrayList<>();
        volatile Integer forcedStatus;
        volatile boolean down;

        @Override
        public Mono<HttpResponse> send(HttpRequest request) {
            if (this.down) {
                return Mono.error(new ConnectException("Connection refused"));
            }
            String auth = request.getHeaders().getValue(HttpHeaderName.AUTHORIZATION);
            if (auth == null) {
                return Mono.just(new Response(request, 401, Map.of("WWW-Authenticate",
                        "Bearer authorization=\"https://login.microsoftonline.com/" + TENANT_ID + "\", resource=\"https://vault.azure.net\""), "{}"));
            }
            assertThat(auth).isEqualTo("Bearer jeton-de-test");
            String path = request.getUrl().getPath();
            synchronized (this.requests) {
                this.requests.add(request.getHttpMethod() + " " + path);
            }
            if (this.forcedStatus != null) {
                return Mono.just(new Response(request, this.forcedStatus, Map.of(), "{\"error\":{\"code\":\"Forbidden\",\"message\":\"Caller is not authorized\"}}"));
            }
            String[] parts = path.replaceAll("/+$", "").split("/");
            String name = parts.length > 2 ? parts[2] : "";
            if (path.startsWith("/secrets/") && request.getHttpMethod() == HttpMethod.PUT) {
                if (this.deleted.containsKey(name)) {
                    return Mono.just(new Response(request, 409, Map.of(), "{\"error\":{\"code\":\"Conflict\",\"message\":\"Secret " + name
                            + " is currently in a deleted but recoverable state\",\"innererror\":{\"code\":\"ObjectIsDeletedButRecoverable\"}}}"));
                }
                return body(request).map(json -> {
                    String value = JSON.readTree(json).path("value").asString();
                    this.secrets.put(name, value);
                    return new Response(request, 200, Map.of(), bundle(name, value));
                });
            }
            if (path.startsWith("/secrets/") && request.getHttpMethod() == HttpMethod.GET) {
                String value = this.secrets.get(name);
                return Mono.just(value == null
                        ? new Response(request, 404, Map.of(), "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"A secret with (name/id) " + name + " was not found\"}}")
                        : new Response(request, 200, Map.of(), bundle(name, value)));
            }
            if (path.startsWith("/secrets/") && request.getHttpMethod() == HttpMethod.DELETE) {
                String value = this.secrets.remove(name);
                if (value == null) {
                    return Mono.just(new Response(request, 404, Map.of(), "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"not found\"}}"));
                }
                this.deleted.put(name, value);
                return Mono.just(new Response(request, 200, Map.of(), deletedBundle(name)));
            }
            if (path.startsWith("/deletedsecrets/") && path.endsWith("/recover") && request.getHttpMethod() == HttpMethod.POST) {
                String value = this.deleted.remove(name);
                this.secrets.put(name, value);
                return Mono.just(new Response(request, 200, Map.of(), bundle(name, value)));
            }
            if (path.startsWith("/deletedsecrets/") && request.getHttpMethod() == HttpMethod.GET) {
                return Mono.just(this.deleted.containsKey(name) ? new Response(request, 200, Map.of(), deletedBundle(name))
                        : new Response(request, 404, Map.of(), "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"not found\"}}"));
            }
            return Mono.just(new Response(request, 400, Map.of(), "{\"error\":{\"code\":\"BadParameter\",\"message\":\"" + path + "\"}}"));
        }

        static Mono<String> body(HttpRequest request) {
            return request.getBodyAsBinaryData() == null ? Mono.just("{}") : Mono.just(request.getBodyAsBinaryData().toString());
        }

        static String bundle(String name, String value) {
            return JSON.writeValueAsString(Map.of("value", value, "id", VAULT + "/secrets/" + name + "/0123456789abcdef",
                    "attributes", Map.of("enabled", true, "created", 1761552000, "updated", 1761552000, "recoveryLevel", "Recoverable+Purgeable")));
        }

        static String deletedBundle(String name) {
            return JSON.writeValueAsString(Map.of("id", VAULT + "/secrets/" + name + "/0123456789abcdef",
                    "recoveryId", VAULT + "/deletedsecrets/" + name, "deletedDate", 1761552000, "scheduledPurgeDate", 1762156800,
                    "attributes", Map.of("enabled", true, "created", 1761552000, "updated", 1761552000, "recoveryLevel", "Recoverable+Purgeable")));
        }
    }

    static final class Response extends HttpResponse {
        private final int status;
        private final HttpHeaders headers = new HttpHeaders();
        private final byte[] body;

        Response(HttpRequest request, int status, Map<String, String> headers, String body) {
            super(request);
            this.status = status;
            headers.forEach(this.headers::set);
            this.headers.set(HttpHeaderName.CONTENT_TYPE, "application/json; charset=utf-8");
            this.body = body.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int getStatusCode() {
            return this.status;
        }

        @Override
        @Deprecated
        public String getHeaderValue(String name) {
            return this.headers.getValue(HttpHeaderName.fromString(name));
        }

        @Override
        public HttpHeaders getHeaders() {
            return this.headers;
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.just(ByteBuffer.wrap(this.body));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(this.body);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return Mono.just(new String(this.body, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(Charset charset) {
            return Mono.just(new String(this.body, charset));
        }
    }

    final FakeKeyVault fake = new FakeKeyVault();
    final TokenCredential credential = request -> Mono.just(new AccessToken("jeton-de-test", OffsetDateTime.now().plusHours(1)));
    final AzureKeyVaultSecretStoreAdapter adapter = new AzureKeyVaultSecretStoreAdapter(c -> new SecretClientBuilder()
            .vaultUrl(c.parameter("vault_url"))
            .credential(this.credential)
            .httpClient(this.fake)
            .retryOptions(new RetryOptions(new FixedDelayOptions(0, Duration.ofMillis(1))))
            .buildAsyncClient());

    static SecretStoreConnection connection(Map<String, String> extra) {
        Map<String, String> params = new java.util.HashMap<>(Map.of("vault_url", VAULT, "tenant_id", TENANT_ID, "client_id", CLIENT_ID));
        params.putAll(extra);
        return new SecretStoreConnection("azure-key-vault", "energie-demo", params, Map.of("client_secret", "secret-du-principal"));
    }

    static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    @Test
    @DisplayName("écrire, relire, remplacer, supprimer par le SDK : le nom est <name_prefix>-<id du secret>")
    void roundTrip() {
        SecretStoreConnection c = connection(Map.of());
        adapter.validate(c);
        String ref = adapter.write(c, "4f1c2d3e-0000-4000-8000-000000000001", "valeur-1").block();
        assertThat(ref).isEqualTo("graal-4f1c2d3e-0000-4000-8000-000000000001");
        assertThat(fake.secrets).containsEntry(ref, "valeur-1");
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-1");
        adapter.write(c, "4f1c2d3e-0000-4000-8000-000000000001", "valeur-2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-2");
        adapter.delete(c, ref).block();
        assertThat(fake.secrets).doesNotContainKey(ref);
        assertThat(fake.deleted).containsKey(ref);
        assertThatThrownBy(() -> adapter.read(c, ref).block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_VALUE_MISSING"));
        adapter.delete(c, ref).block(); // déjà absent : pas une erreur
    }

    @Test
    @DisplayName("réécrire un nom supprimé (rétention) : restauré d'abord, puis écrit — la migration aller, retour, aller passe")
    void rewriteRecoversADeletedName() {
        SecretStoreConnection c = connection(Map.of("name_prefix", "equipe-data"));
        String ref = adapter.write(c, "s1", "v1").block();
        adapter.delete(c, ref).block();
        assertThat(adapter.write(c, "s1", "v2").block()).isEqualTo("equipe-data-s1");
        assertThat(fake.secrets).containsEntry("equipe-data-s1", "v2");
        assertThat(fake.requests).anyMatch(r -> r.endsWith("/deletedsecrets/equipe-data-s1/recover"));
    }

    @Test
    @DisplayName("la sonde écrit puis relit <name_prefix>-check, et le garde")
    void checkKeepsTheProbe() {
        adapter.check(connection(Map.of())).block();
        assertThat(fake.secrets).containsKey("graal-check");
    }

    @Test
    @DisplayName("403 du coffre → SECRET_STORE_DENIED (502) ; réseau coupé → SECRET_STORE_UNAVAILABLE (502) ; jamais le message du SDK")
    void failuresAreNamed() {
        SecretStoreConnection c = connection(Map.of());
        fake.forcedStatus = 403;
        assertThatThrownBy(() -> adapter.read(c, "graal-x").block())
                .isInstanceOf(BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"))
                .hasMessageNotContaining("Caller is not authorized");
        fake.forcedStatus = 503;
        assertThatThrownBy(() -> adapter.write(c, "x", "y").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
        fake.forcedStatus = null;
        fake.down = true;
        assertThatThrownBy(() -> adapter.check(c).block())
                .isInstanceOf(BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
        assertThat(AzureKeyVaultSecretStoreAdapter.named(new com.azure.core.exception.ClientAuthenticationException("AADSTS7000215: Invalid client secret", null), null))
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_DENIED"))
                .hasMessageNotContaining("AADSTS");
    }

    @Test
    @DisplayName("validation : seuls les domaines de Key Vault d'Azure, GUID, identifiant requis, identité managée = ambiante")
    void validation() {
        for (String wrong : List.of("https://evil.example", "http://graal-test-kv.vault.azure.net", "https://graal-test-kv.vault.azure.net.evil.example",
                "https://graal-test-kv.vault.azure.net/secrets", "https://ab.vault.azure.net")) {
            assertThatThrownBy(() -> adapter.validate(connection(Map.of("vault_url", wrong)))).as(wrong)
                    .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"));
        }
        assertThatThrownBy(() -> adapter.validate(connection(Map.of("tenant_id", "pas-un-guid")))).hasMessageContaining("GUID");
        assertThatThrownBy(() -> adapter.validate(new SecretStoreConnection("azure-key-vault", "t",
                Map.of("vault_url", VAULT, "tenant_id", TENANT_ID, "client_id", CLIENT_ID), Map.of()))).hasMessageContaining("client_secret");
        assertThatThrownBy(() -> adapter.validate(connection(Map.of("endpoint", "x")))).hasMessageContaining("unknown parameter endpoint");
        SecretStoreConnection managed = new SecretStoreConnection("azure-key-vault", "t", Map.of("vault_url", VAULT, "auth", "managed-identity"), Map.of());
        adapter.validate(managed);
        assertThat(adapter.usesAmbientIdentity(managed)).isTrue();
        assertThat(adapter.usesAmbientIdentity(connection(Map.of()))).isFalse();
        assertThat(AzureKeyVaultSecretStoreAdapter.authorityHost("https://x-kv.vault.azure.cn")).isEqualTo(AzureAuthorityHosts.AZURE_CHINA);
        assertThat(AzureKeyVaultSecretStoreAdapter.authorityHost(VAULT)).isEqualTo(AzureAuthorityHosts.AZURE_PUBLIC_CLOUD);
        assertThat(connection(Map.of()).toString()).doesNotContain("secret-du-principal");
    }

    @Test
    @DisplayName("le client du SDK se construit sans réseau (service principal) : le chemin de production compile et s'assemble")
    void productionClientBuilds() {
        SecretAsyncClient client = AzureKeyVaultSecretStoreAdapter.sdkClient(connection(Map.of()));
        assertThat(client.getVaultUrl()).isEqualTo(VAULT);
    }
}
