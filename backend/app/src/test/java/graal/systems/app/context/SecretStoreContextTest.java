package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SecretStoreConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le coffre externe d'un locataire par la VRAIE API (ADR 0095) : routes, droits, vérification avant
 * enregistrement, identifiants jamais rendus ni en clair en base, une valeur de {@code POST /secrets} qui part dans le
 * coffre externe (la colonne ne garde que la référence), un coffre coupé nommé en 502, la lecture d'un secret qui n'en
 * dépend pas, la migration retour et le retrait.
 *
 * <p>Le fournisseur est un coffre EN MÉMOIRE ({@code memoire-test}) ajouté à ce contexte : les trois vrais
 * fournisseurs sont prouvés chacun par leur test (Vault réel par Testcontainers, Azure réel et doublé, AWS doublé), et
 * la garde de destination refuserait un Vault de test sur la boucle locale.</p>
 */
@Import(SecretStoreContextTest.MemoryStoreConfiguration.class)
@TestPropertySource(properties = "graal.secrets.external.providers=azure-key-vault,hashicorp-vault,aws-secrets-manager,memoire-test")
class SecretStoreContextTest extends FullContextTest {

    static final MediaType SECRET = MediaType.parseMediaType("application/vnd.graal.systems.v1.secret+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");
    static final String TOKEN = "jeton-du-coffre-de-test";
    /** La valeur d'un secret, en base64 comme l'envoie la console (construite ici : pas de littéral pris pour une fuite). */
    static final String VALUE = java.util.Base64.getEncoder().encodeToString("valeur-de-test".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    /** Un coffre externe en mémoire, qu'on peut couper. */
    static final class MemoryStore implements ExternalSecretStoreAdapter {
        final Map<String, String> values = new ConcurrentHashMap<>();
        volatile boolean down;

        @Override
        public String provider() {
            return "memoire-test";
        }

        @Override
        public void validate(SecretStoreConnection c) {
            if (c.credential("token") == null) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("token is required");
            }
        }

        @Override
        public List<String> storeIdentity() {
            return List.of("bucket");
        }

        @Override
        public boolean usesAmbientIdentity(SecretStoreConnection c) {
            return false;
        }

        private <T> Mono<T> guard(java.util.function.Supplier<T> work) {
            return Mono.fromSupplier(() -> {
                if (this.down) {
                    throw StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway("memoire-test", "down");
                }
                return work.get();
            });
        }

        @Override
        public Mono<String> write(SecretStoreConnection c, String secretId, String value) {
            return guard(() -> {
                this.values.put(c.tenantId() + "/" + secretId, value);
                return c.tenantId() + "/" + secretId;
            });
        }

        @Override
        public Mono<String> read(SecretStoreConnection c, String reference) {
            return guard(() -> this.values.get(reference));
        }

        @Override
        public Mono<Void> delete(SecretStoreConnection c, String reference) {
            return guard(() -> this.values.remove(reference)).then();
        }

        @Override
        public Mono<Void> check(SecretStoreConnection c) {
            return write(c, "check", "sonde").then();
        }
    }

    @TestConfiguration
    static class MemoryStoreConfiguration {
        @Bean
        MemoryStore memoireTestSecretStore() {
            return new MemoryStore();
        }
    }

    @Autowired
    MemoryStore memory;

    private String createdSecret;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.memory.down = false;
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.secret_store where tenant_id = '" + FullContext.TENANT_A + "'");
        if (this.createdSecret != null) {
            FullContext.sql("delete from s_system.secret where id = '" + this.createdSecret + "'");
        }
        this.memory.values.clear();
    }

    private EntityExchangeResult<String> call(HttpMethod method, String path, String subject, String body, MediaType type) {
        var spec = this.client.method(method).uri("/api/v1" + path)
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, subject))
                .accept(MediaType.APPLICATION_JSON, SECRET);
        return (body == null ? spec : spec.contentType(type).bodyValue(body)).exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> alice(HttpMethod method, String path, String body) {
        return call(method, path, "sub-a", body, MediaType.APPLICATION_JSON);
    }

    private static final String DESIGNATE = "{\"provider\":\"memoire-test\",\"parameters\":{\"bucket\":\"b1\"},\"credentials\":{\"token\":\"" + TOKEN + "\"}}";

    @Test
    @DisplayName("sans /tenant/admin : 403 sur les cinq opérations, et le coffre n'est jamais appelé")
    void rightsComeFirst() {
        for (Object[] op : new Object[][]{{HttpMethod.GET, "/secret-store", null}, {HttpMethod.PUT, "/secret-store", DESIGNATE},
                {HttpMethod.DELETE, "/secret-store", null}, {HttpMethod.POST, "/secret-store/check", "{}"},
                {HttpMethod.POST, "/secret-store/migrate", "{\"to\":\"database\"}"}}) {
            EntityExchangeResult<String> r = call((HttpMethod) op[0], (String) op[1], "sub-c", (String) op[2], MediaType.APPLICATION_JSON);
            assertThat(r.getStatus().value()).as(op[0] + " " + op[1] + " : " + r.getResponseBody()).isEqualTo(403);
        }
        assertThat(this.memory.values).isEmpty();
        // l'administrateur d'un AUTRE locataire ne lit pas celui-ci
        EntityExchangeResult<String> cross = this.client.get().uri("/api/v1/secret-store")
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_B, "sub-b"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(cross.getStatus().value()).isIn(401, 403);
    }

    @Test
    @DisplayName("désigner, écrire dans le coffre externe, coffre coupé en 502 nommé, ramener en base, retirer")
    void lifecycle() {
        EntityExchangeResult<String> initial = alice(HttpMethod.GET, "/secret-store", null);
        assertThat(initial.getStatus().value()).isEqualTo(200);
        assertThat(initial.getResponseBody()).contains("\"provider\":\"database\"").contains("memoire-test");

        // vérifié AVANT d'être enregistré
        this.memory.down = true;
        EntityExchangeResult<String> refused = alice(HttpMethod.PUT, "/secret-store", DESIGNATE);
        assertThat(refused.getStatus().value()).as(refused.getResponseBody()).isEqualTo(502);
        assertThat(refused.getResponseBody()).contains("SECRET_STORE_UNAVAILABLE");
        assertThat(FullContext.queryString("select count(*)::text from s_system.secret_store where tenant_id = '" + FullContext.TENANT_A + "'")).isEqualTo("0");
        this.memory.down = false;

        EntityExchangeResult<String> designated = alice(HttpMethod.PUT, "/secret-store", DESIGNATE);
        assertThat(designated.getStatus().value()).as(designated.getResponseBody()).isEqualTo(200);
        assertThat(designated.getResponseBody()).contains("\"credentials_set\":[\"token\"]").contains("\"writes\":\"external\"").doesNotContain(TOKEN);
        assertThat(FullContext.queryString("select credentials from s_system.secret_store where tenant_id = '" + FullContext.TENANT_A + "'"))
                .startsWith("enc:v2:").doesNotContain(TOKEN);
        assertThat(alice(HttpMethod.GET, "/secret-store", null).getResponseBody()).doesNotContain(TOKEN);

        // une valeur de POST /secrets part dans le coffre externe ; la colonne ne garde que la référence
        String name = "coffre-" + UUID.randomUUID();
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/secrets", "sub-a",
                "{\"name\":\"" + name + "\",\"data\":\"" + VALUE + "\"}", SECRET);
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        this.createdSecret = FullContext.queryString("select id from s_system.secret where name = '" + name + "'");
        assertThat(FullContext.queryString("select data from s_system.secret where id = '" + this.createdSecret + "'"))
                .isEqualTo("ext:v1:memoire-test:" + FullContext.TENANT_A + "/" + this.createdSecret);
        assertThat(this.memory.values).containsEntry(FullContext.TENANT_A + "/" + this.createdSecret, VALUE);
        assertThat(alice(HttpMethod.GET, "/secret-store", null).getResponseBody()).contains("\"external\":1");

        // coffre coupé : lire le secret (sans sa valeur) marche, remplacer sa valeur est un 502 nommé
        this.memory.down = true;
        assertThat(call(HttpMethod.GET, "/secrets/" + this.createdSecret, "sub-a", null, null).getStatus().value()).isEqualTo(200);
        EntityExchangeResult<String> patched = call(HttpMethod.PATCH, "/secrets/" + this.createdSecret, "sub-a",
                "[{\"op\":\"replace\",\"path\":\"/data\",\"value\":\"YXV0cmU=\"}]", PATCH);
        assertThat(patched.getStatus().value()).as(patched.getResponseBody()).isEqualTo(502);
        assertThat(patched.getResponseBody()).contains("SECRET_STORE_UNAVAILABLE");
        EntityExchangeResult<String> check = alice(HttpMethod.POST, "/secret-store/check", "{}");
        assertThat(check.getStatus().value()).isEqualTo(200);
        assertThat(check.getResponseBody()).contains("\"ok\":false").contains("SECRET_STORE_UNAVAILABLE");
        this.memory.down = false;

        // retirer pendant qu'une valeur y vit : 409 ; ramener en base, puis retirer
        EntityExchangeResult<String> inUse = alice(HttpMethod.DELETE, "/secret-store", null);
        assertThat(inUse.getStatus().value()).as(inUse.getResponseBody()).isEqualTo(409);
        assertThat(inUse.getResponseBody()).contains("SECRET_STORE_IN_USE");
        EntityExchangeResult<String> back = alice(HttpMethod.POST, "/secret-store/migrate", "{\"to\":\"database\"}");
        assertThat(back.getStatus().value()).as(back.getResponseBody()).isEqualTo(200);
        assertThat(back.getResponseBody()).contains("\"moved\":1").contains("\"failed\":0");
        assertThat(FullContext.queryString("select data from s_system.secret where id = '" + this.createdSecret + "'")).startsWith("enc:v2:");
        assertThat(this.memory.values).doesNotContainKey(FullContext.TENANT_A + "/" + this.createdSecret);
        assertThat(alice(HttpMethod.DELETE, "/secret-store", null).getStatus().value()).isEqualTo(204);
        EntityExchangeResult<String> gone = alice(HttpMethod.DELETE, "/secret-store", null);
        assertThat(gone.getStatus().value()).isEqualTo(404);
        assertThat(gone.getResponseBody()).contains("SECRET_STORE_NOT_FOUND");
    }

    @Test
    @DisplayName("refus nommés : fournisseur inconnu 400, paramètre invalide 400, identité ambiante 501, migrer sans coffre 409")
    void namedRefusals() {
        EntityExchangeResult<String> unknown = alice(HttpMethod.PUT, "/secret-store", "{\"provider\":\"gcp-secret-manager\"}");
        assertThat(unknown.getStatus().value()).isEqualTo(400);
        assertThat(unknown.getResponseBody()).contains("SECRET_STORE_INVALID");
        EntityExchangeResult<String> azure = alice(HttpMethod.PUT, "/secret-store",
                "{\"provider\":\"azure-key-vault\",\"parameters\":{\"vault_url\":\"https://evil.example\"}}");
        assertThat(azure.getStatus().value()).isEqualTo(400);
        EntityExchangeResult<String> ambient = alice(HttpMethod.PUT, "/secret-store",
                "{\"provider\":\"azure-key-vault\",\"parameters\":{\"vault_url\":\"https://graal-kv.vault.azure.net\",\"auth\":\"managed-identity\"}}");
        assertThat(ambient.getStatus().value()).as(ambient.getResponseBody()).isEqualTo(501);
        assertThat(ambient.getResponseBody()).contains("ambient-identity");
        EntityExchangeResult<String> migrate = alice(HttpMethod.POST, "/secret-store/migrate", "{\"to\":\"external\"}");
        assertThat(migrate.getStatus().value()).isEqualTo(409);
        assertThat(migrate.getResponseBody()).contains("SECRET_STORE_NOT_CONFIGURED");
    }
}
