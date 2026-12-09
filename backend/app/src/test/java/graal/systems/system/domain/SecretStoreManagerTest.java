// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.SecretStoreSettings;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.adapter.SecretStoreRepositoryAdapter;
import graal.systems.vault.RoutingTenantSecretStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le coffre externe d'un locataire (ADR 0095), sans base ni réseau : un fournisseur en mémoire, les deux tables en
 * mémoire, le VRAI chiffrement en base. Désigner (vérifié avant d'être enregistré), écrire et lire par la forme,
 * migrer aller et retour, retirer, et les refus nommés.
 */
class SecretStoreManagerTest {

    static final String SALT = "0123456789abcdef0123456789abcdef";

    /** Un coffre externe en mémoire, qu'on peut couper. */
    static final class MemoryStore implements ExternalSecretStoreAdapter {
        final Map<String, String> values = new ConcurrentHashMap<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean down;

        @Override
        public String provider() {
            return "memoire";
        }

        @Override
        public void validate(SecretStoreConnection c) {
            if (c.parameter("bucket") == null) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("bucket is required");
            }
            if (!"ambiante".equals(c.parameter("auth")) && c.credential("token") == null) {
                throw StandardErrorCodes.SECRET_STORE_INVALID.wrapAsException("token is required");
            }
        }

        @Override
        public List<String> storeIdentity() {
            return List.of("bucket");
        }

        @Override
        public boolean usesAmbientIdentity(SecretStoreConnection c) {
            return "ambiante".equals(c.parameter("auth"));
        }

        private <T> Mono<T> guard(SecretStoreConnection c, java.util.function.Supplier<T> work) {
            return Mono.fromSupplier(() -> {
                this.calls.incrementAndGet();
                if (this.down) {
                    throw StandardErrorCodes.SECRET_STORE_UNAVAILABLE.badGateway("memoire", "down");
                }
                if (!"bon-jeton".equals(c.credential("token"))) {
                    throw StandardErrorCodes.SECRET_STORE_DENIED.badGateway("memoire", "HTTP 403");
                }
                return work.get();
            });
        }

        @Override
        public Mono<String> write(SecretStoreConnection c, String secretId, String value) {
            return guard(c, () -> {
                String ref = c.parameter("bucket") + "/" + c.tenantId() + "/" + secretId;
                this.values.put(ref, value);
                return ref;
            });
        }

        @Override
        public Mono<String> read(SecretStoreConnection c, String reference) {
            return guard(c, () -> {
                String v = this.values.get(reference);
                if (v == null) {
                    throw StandardErrorCodes.SECRET_STORE_VALUE_MISSING.badGateway("memoire", reference);
                }
                return v;
            });
        }

        @Override
        public Mono<Void> delete(SecretStoreConnection c, String reference) {
            return guard(c, () -> this.values.remove(reference)).then();
        }

        @Override
        public Mono<Void> check(SecretStoreConnection c) {
            return write(c, "check", "sonde").flatMap(ref -> read(c, ref)).then();
        }
    }

    static final class MemorySettings implements SecretStoreRepositoryAdapter {
        final Map<String, SecretStoreSettings> rows = new ConcurrentHashMap<>();

        @Override
        public Mono<SecretStoreSettings> findByTenant(String tenantId) {
            return Mono.justOrEmpty(this.rows.get(tenantId));
        }

        @Override
        public Mono<SecretStoreSettings> save(SecretStoreSettings settings) {
            this.rows.put(settings.tenantId(), settings);
            return Mono.just(settings);
        }

        @Override
        public Mono<Boolean> deleteByTenant(String tenantId) {
            return Mono.just(this.rows.remove(tenantId) != null);
        }
    }

    static final class MemorySecrets implements SecretRepositoryAdapter {
        final Map<String, Secret> rows = new LinkedHashMap<>();
        final Set<String> concurrentlyChanged = ConcurrentHashMap.newKeySet();

        @Override
        public Flux<Secret> findSecrets(Tenant tenant) {
            return Flux.fromIterable(new ArrayList<>(this.rows.values())).map(MemorySecrets::copy);
        }

        @Override
        public Mono<Secret> findSecretById(Tenant tenant, String id) {
            return Mono.justOrEmpty(this.rows.get(id)).map(MemorySecrets::copy);
        }

        @Override
        public Mono<Secret> createSecret(Tenant tenant, Secret secret) {
            this.rows.put(secret.getId(), copy(secret));
            return Mono.just(secret);
        }

        @Override
        public Mono<Void> deleteSecret(Tenant tenant, Secret secret) {
            this.rows.remove(secret.getId());
            return Mono.empty();
        }

        @Override
        public Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids) {
            return Flux.fromIterable(ids).flatMap(id -> findSecretById(tenant, id));
        }

        @Override
        public Mono<Secret> updateSecret(Tenant tenant, Secret secret) {
            this.rows.put(secret.getId(), copy(secret));
            return Mono.just(secret);
        }

        @Override
        public Mono<Boolean> replaceData(Tenant tenant, String id, String expected, String replacement) {
            Secret row = this.rows.get(id);
            if (row == null || this.concurrentlyChanged.contains(id) || !expected.equals(row.getData())) {
                return Mono.just(false);
            }
            row.setData(replacement);
            return Mono.just(true);
        }

        @Override
        public Mono<long[]> countData(Tenant tenant, String prefix) {
            long with = this.rows.values().stream().filter(s -> s.getData() != null && s.getData().startsWith(prefix)).count();
            long without = this.rows.values().stream().filter(s -> s.getData() != null && !s.getData().startsWith(prefix)).count();
            return Mono.just(new long[]{with, without});
        }

        static Secret copy(Secret s) {
            Secret c = new Secret();
            c.setId(s.getId());
            c.setData(s.getData());
            c.setName(s.getName());
            return c;
        }
    }

    final MemoryStore memory = new MemoryStore();
    final MemorySettings settings = new MemorySettings();
    final MemorySecrets secrets = new MemorySecrets();
    final RoutingTenantSecretStore store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
    final RbacService rbac = Mockito.mock(RbacService.class);
    final TenantSecretValues values = new TenantSecretValues(store, settings, List.of(memory), Duration.ofSeconds(2));
    final Tenant tenant = new Tenant();
    boolean allowed = true;

    SecretStoreManager manager(String providers, boolean ambient) {
        return new SecretStoreManager(values, settings, secrets, rbac, providers, ambient);
    }

    @BeforeEach
    void rights() {
        tenant.setId("locataire-a");
        Mockito.when(rbac.doIfPermission(Mockito.eq(tenant), Mockito.any(Scope.class), Mockito.<Mono<Object>>any()))
                .thenAnswer(a -> this.allowed ? a.getArgument(2) : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    Map<String, Object> designate(SecretStoreManager m) {
        return m.update(tenant, Mono.just(body("provider", "memoire", "parameters", Map.of("bucket", "b1"),
                "credentials", Map.of("token", "bon-jeton")))).block();
    }

    void seedDatabaseSecret(String id, String clear) {
        Secret s = new Secret();
        s.setId(id);
        s.setName(id);
        s.setData(values.sealInDatabase(tenant, id, clear));
        secrets.createSecret(tenant, s).block();
    }

    static String code(Throwable e) {
        return ((InternalException) e).getError().getCode();
    }

    @Test
    @DisplayName("sans coffre externe : provider database, et les valeurs se scellent en base")
    void defaultIsTheDatabase() {
        Map<String, Object> view = manager("memoire", false).find(tenant).block();
        assertThat(view).containsEntry("provider", "database").containsEntry("writes", "database")
                .containsEntry("providers", List.of("memoire")).containsEntry("ambient_identity", false)
                .doesNotContainKey("credentials_set");
        assertThat(values.seal(tenant, "s1", "clair").block()).startsWith("enc:v2:");
        assertThat(memory.calls).hasValue(0);
    }

    @Test
    @DisplayName("désigner : vérifié AVANT d'être enregistré ; identifiants scellés en base, jamais rendus (noms seulement)")
    void designateChecksThenStoresSealedCredentials() {
        SecretStoreManager m = manager("memoire", false);
        memory.down = true;
        assertThatThrownBy(() -> designate(m)).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
        assertThat(settings.rows).isEmpty();
        memory.down = false;

        Map<String, Object> view = designate(m);
        assertThat(view).containsEntry("provider", "memoire").containsEntry("writes", "external")
                .containsEntry("credentials_set", List.of("token")).containsEntry("parameters", Map.of("bucket", "b1"));
        assertThat(view.toString()).doesNotContain("bon-jeton");
        SecretStoreSettings row = settings.rows.get("locataire-a");
        assertThat(row.sealedCredentials()).startsWith("enc:v2:").doesNotContain("bon-jeton");
        assertThat(store.open(tenant, SecretStoreSettings.credentialsKey("locataire-a"), row.sealedCredentials())).contains("bon-jeton");
    }

    @Test
    @DisplayName("écrire va au coffre externe (référence ext:v1:) ; lire suit la FORME ; un coffre absent ou coupé est nommé")
    void writeAndReadByForm() {
        designate(manager("memoire", false));
        String stored = values.seal(tenant, "s1", "clair").block();
        assertThat(stored).isEqualTo("ext:v1:memoire:b1/locataire-a/s1");
        assertThat(memory.values).containsEntry("b1/locataire-a/s1", "clair");
        assertThat(values.open(tenant, "s1", stored).block()).isEqualTo("clair");
        // une valeur scellée en base AVANT reste lisible
        String old = values.sealInDatabase(tenant, "s0", "ancien");
        assertThat(values.open(tenant, "s0", old).block()).isEqualTo("ancien");

        memory.down = true;
        assertThatThrownBy(() -> values.open(tenant, "s1", stored).block())
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"));
        memory.down = false;
        settings.rows.clear();
        assertThatThrownBy(() -> values.open(tenant, "s1", stored).block())
                .isInstanceOf(graal.systems.core.ConflictException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_NOT_CONFIGURED"));
    }

    @Test
    @DisplayName("un délai dépassé est un coffre injoignable (502), pas un 500")
    void timeoutIsNamed() {
        ExternalSecretStoreAdapter slow = Mockito.mock(ExternalSecretStoreAdapter.class);
        Mockito.when(slow.provider()).thenReturn("lent");
        Mockito.when(slow.read(Mockito.any(), Mockito.any())).thenReturn(Mono.never());
        TenantSecretValues v = new TenantSecretValues(store, settings, List.of(slow), Duration.ofMillis(200));
        settings.rows.put("locataire-a", new SecretStoreSettings("locataire-a", "lent", "external", Map.of(), null, null, null));
        assertThatThrownBy(() -> v.open(tenant, "s", "ext:v1:lent:x").block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_UNAVAILABLE"))
                .hasMessageContaining("no answer");
    }

    @Test
    @DisplayName("migrer vers le coffre externe puis revenir : chaque valeur déplacée, l'écriture concurrente gagne, puis retrait")
    void migrateBothWaysThenRemove() {
        SecretStoreManager m = manager("memoire", false);
        seedDatabaseSecret("s1", "un");
        seedDatabaseSecret("s2", "deux");
        seedDatabaseSecret("s3", "trois");
        designate(m);
        secrets.concurrentlyChanged.add("s3");

        Map<String, Object> out = m.migrate(tenant, Mono.just(body("to", "external"))).block();
        assertThat(out).containsEntry("to", "external").containsEntry("moved", 2L).containsEntry("skipped", 1L).containsEntry("failed", 0L);
        assertThat(secrets.rows.get("s1").getData()).isEqualTo("ext:v1:memoire:b1/locataire-a/s1");
        assertThat(memory.values).containsEntry("b1/locataire-a/s1", "un").doesNotContainKey("b1/locataire-a/s3");
        assertThat(out.get("values")).isEqualTo(Map.of("database", 1L, "external", 2L));
        secrets.concurrentlyChanged.clear();

        // changer de coffre, ou retirer, pendant que des valeurs y vivent : 409
        assertThatThrownBy(() -> m.update(tenant, Mono.just(body("provider", "memoire", "parameters", Map.of("bucket", "b2")))).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_IN_USE"));
        assertThatThrownBy(() -> m.delete(tenant).block()).satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_IN_USE"));
        // une rotation du seul jeton (même coffre) passe, les autres identifiants gardés
        m.update(tenant, Mono.just(body("provider", "memoire", "writes", "database", "parameters", Map.of("bucket", "b1")))).block();
        assertThat(values.seal(tenant, "s9", "neuf").block()).startsWith("enc:v2:");

        Map<String, Object> back = m.migrate(tenant, Mono.just(body("to", "database"))).block();
        assertThat(back).containsEntry("moved", 2L).containsEntry("failed", 0L);
        assertThat(secrets.rows.values()).allSatisfy(s -> assertThat(s.getData()).startsWith("enc:v2:"));
        assertThat(values.open(tenant, "s1", secrets.rows.get("s1").getData()).block()).isEqualTo("un");
        assertThat(memory.values).doesNotContainKeys("b1/locataire-a/s1", "b1/locataire-a/s2");

        assertThat(m.delete(tenant).block()).isTrue();
        assertThat(m.delete(tenant).block()).isNull();
    }

    @Test
    @DisplayName("une valeur qui ne se déplace pas est comptée en échec avec son code, les autres passent")
    void migrationFailureIsCounted() {
        SecretStoreManager m = manager("memoire", false);
        designate(m);
        values.seal(tenant, "perdu", "x").block();
        Secret lost = new Secret();
        lost.setId("perdu");
        lost.setData("ext:v1:memoire:b1/locataire-a/perdu");
        secrets.createSecret(tenant, lost).block();
        memory.values.clear();
        seedDatabaseSecret("ok", "y");
        Map<String, Object> back = m.migrate(tenant, Mono.just(body("to", "database"))).block();
        assertThat(back).containsEntry("failed", 1L);
        assertThat(back.get("failures")).isEqualTo(List.of(Map.of("secret_id", "perdu", "code", "SECRET_STORE_VALUE_MISSING")));
    }

    @Test
    @DisplayName("refus : fournisseur inconnu (400), non admis (501), identité ambiante fermée (501), identifiant sous parameters (400)")
    void refusals() {
        assertThatThrownBy(() -> manager("memoire", false).update(tenant, Mono.just(body("provider", "gcp"))).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID"));
        assertThatThrownBy(() -> manager("", false).update(tenant, Mono.just(body("provider", "memoire"))).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("secret-store/memoire");
        assertThatThrownBy(() -> manager("memoire", false).update(tenant, Mono.just(body("provider", "memoire",
                "parameters", Map.of("bucket", "b1", "auth", "ambiante")))).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining("ambient-identity");
        assertThatThrownBy(() -> manager("memoire", false).update(tenant, Mono.just(body("provider", "memoire",
                "parameters", Map.of("bucket", "b1", "token", "fuite")))).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_INVALID")).hasMessageContaining("credential");
        assertThatThrownBy(() -> manager("memoire", false).migrate(tenant, Mono.just(body("to", "external"))).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("SECRET_STORE_NOT_CONFIGURED"));
        assertThat(memory.calls).hasValue(0);
    }

    @Test
    @DisplayName("sans le droit : rien n'est lu ni écrit, le coffre externe n'est jamais appelé")
    void noRightNoCall() {
        allowed = false;
        SecretStoreManager m = manager("memoire", false);
        assertThatThrownBy(() -> designate(m)).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThatThrownBy(() -> m.check(tenant).block()).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThat(memory.calls).hasValue(0);
        assertThat(settings.rows).isEmpty();
    }

    @Test
    @DisplayName("vérifier rend 200 ok:false avec le code nommé, jamais une erreur")
    void checkReportsTheCode() {
        SecretStoreManager m = manager("memoire", false);
        assertThat(m.check(tenant).block()).containsEntry("ok", true).containsEntry("provider", "database");
        designate(m);
        memory.down = true;
        Map<String, Object> r = m.check(tenant).block();
        assertThat(r).containsEntry("ok", false).containsEntry("code", "SECRET_STORE_UNAVAILABLE").containsKey("duration_ms");
    }
}
