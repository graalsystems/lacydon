package graal.systems.app.secrets;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.extension.SealedValueOwner;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.vault.RoutingTenantSecretStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0039 (2026-10-10) on a REAL migrated database: the rotation of the tenant vault's root.
 * Values sealed under the OLD root (formats {@code v1} and {@code v2}) are placed in the SIX
 * sealed locations of graal; the rotation, with the new root current and the old one as
 * previous, takes them all over; a store that knows ONLY the new root opens them, to the
 * original plaintext; a second pass rewrites nothing; an unreadable value is counted, not blocking.
 */
class TenantSecretsRotationContextTest extends FullContextTest {

    static final String OLD_ROOT = "old-root-" + UUID.randomUUID();
    static final String NEW_ROOT = "new-root-" + UUID.randomUUID();
    static final String TENANT = "rot-tenant";

    final List<String[]> created = new ArrayList<>();

    @AfterEach
    void clean() {
        for (String[] row : this.created) {
            FullContext.sql("delete from " + row[0] + " where id = '" + row[1] + "'");
        }
    }

    static TenantSecretStore store(String current, String... previous) {
        return new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(current, List.of(previous)));
    }

    TenantSecretsRotation rotation(TenantSecretStore store, SealedValueOwner... modules) {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("store", store);
        beans.registerSingleton("leader", LeaderElection.ALWAYS);
        for (int i = 0; i < modules.length; i++) {
            beans.registerSingleton("module-" + i, modules[i]);
        }
        return new TenantSecretsRotation(this.context.getBean(DatabaseClient.class), beans.getBeanProvider(TenantSecretStore.class),
                beans.getBeanProvider(LeaderElection.class), beans.getBeanProvider(SealedValueOwner.class), false);
    }

    static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        return tenant;
    }

    /** Inserts a row, filling each NOT NULL column without a default with a value of its type. */
    void insert(String table, String id, Map<String, String> values) throws Exception {
        String[] parts = table.split("\\.");
        List<String> columns = new ArrayList<>(values.keySet());
        List<String> literals = new ArrayList<>();
        values.values().forEach(v -> literals.add(v == null ? "null" : "'" + v.replace("'", "''") + "'"));
        try (Connection c = FullContext.connection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select column_name, data_type from information_schema.columns where table_schema = '"
                     + parts[0] + "' and table_name = '" + parts[1].replace("\"", "") + "' and is_nullable = 'NO' and column_default is null")) {
            while (rs.next()) {
                String column = rs.getString(1);
                if (columns.contains(column) || column.equals("id")) {
                    continue;
                }
                String type = rs.getString(2);
                columns.add(column);
                literals.add(type.contains("timestamp") ? "now()" : type.equals("boolean") ? "false"
                        : type.contains("int") || type.equals("numeric") || type.equals("bigint") ? "0"
                        : type.contains("json") ? "'{}'" : "'rot'");
            }
        }
        columns.addFirst("id");
        literals.addFirst("'" + id + "'");
        FullContext.sql("insert into " + table + "(" + String.join(", ", columns.stream().map(c -> "\"" + c + "\"").toList())
                + ") values (" + String.join(", ", literals) + ")");
        this.created.add(new String[]{table, id});
    }

    @Test
    @DisplayName("the six sealed locations are taken over under the new root, and open WITHOUT the old one")
    void everySealedValueIsRotated() throws Exception {
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String idp = "rot-idp-" + suffix, identity = "rot-identity-" + suffix, secret = "rot-secret-" + suffix,
                infra = "rot-infra-" + suffix, device = "rot-device-" + suffix;
        Tenant tenant = tenant();
        FullContext.sql("delete from s_tenant.tenant where id = '" + TENANT + "'");
        insert("s_tenant.tenant", TENANT, Map.of("name", TENANT, "email", "rot@graal.test", "metadata",
                "{\"agent-client-secret\":\"" + old.seal(tenant, "agent-client-secret", "clair-agent") + "\","
                        + "\"proxy-client-secret\":\"" + sealV1(old, tenant, "proxy-client-secret", "clair-proxy") + "\","
                        + "\"realm\":\"rot\"}"));
        insert("s_iam.identity_provider", idp, Map.of("tenant_id", TENANT, "type", "oidc", "name", "idp",
                "client_secret", old.seal(tenant, "identity-provider:" + idp + ":client_secret", "clair-idp")));
        insert("s_iam.identity", identity, Map.of("tenant_id", TENANT, "secret", sealV1(old, tenant, "identity:" + identity, "clair-identity")));
        insert("s_system.secret", secret, Map.of("tenant_id", TENANT, "data", old.seal(tenant, "secret/" + secret, "clair-secret")));
        insert("s_system.infrastructure", infra, Map.of("tenant_id", TENANT, "type", "private", "target",
                "{\"type\":\"kubeconfig\",\"kubeconfig\":\"" + old.seal(tenant, "kubeconfig:infrastructure:" + infra, "clair-kube-infra") + "\"}"));
        // 2026-10-30: the secret metadata of a GLOBAL infrastructure, sealed under the platform tenant.
        String infraMeta = "rot-infra-meta-" + suffix;
        Tenant platform = new Tenant();
        platform.setId(graal.systems.core.SharedConstants.ADMIN_TENANT);
        insert("s_system.infrastructure", infraMeta, Map.of("type", "kubernetes", "metadata",
                "{\"custom-blob-storage-access-secret\":\"" + old.seal(platform, "infrastructure:" + infraMeta + ":metadata:custom-blob-storage-access-secret", "clair-s3")
                        + "\",\"custom-blob-storage-region\":\"us-east-1\"}"));
        // 2026-10-31: the secret metadata of a tenant's configuration on an infrastructure.
        String config = "rot-itc-" + suffix;
        insert("s_system.infrastructure_tenant_configuration", config, Map.of("tenant_id", TENANT, "infrastructure_id", infra, "metadata",
                "{\"peering-password\":\"" + old.seal(tenant, "infrastructure-tenant-configuration:" + config + ":metadata:peering-password", "clair-peering")
                        + "\",\"vpc\":\"vpc-1\"}"));
        insert("s_system.device", device, Map.of("tenant_id", TENANT, "target",
                "{\"type\":\"kubeconfig\",\"kubeconfig\":\"" + old.seal(tenant, "kubeconfig:device:" + device, "clair-kube-device") + "\"}"));

        TenantSecretStore rotating = store(NEW_ROOT, OLD_ROOT);
        String oldKid = old.currentKeyId();
        TenantSecretsRotation.Report before = rotation(rotating).status().block();
        assertThat(before.valuesByKeyId()).containsKey(oldKid).containsKey("v1");

        TenantSecretsRotation.Report after = rotation(rotating).rotate().block();
        assertThat(after.resealed()).as("resealed values").isGreaterThanOrEqualTo(8);
        String newKid = ((RoutingTenantSecretStore) rotating).currentKeyId();
        // The report covers the whole shared database: NO value of OUR tenant carries the old root.
        assertThat(FullContext.queryString("select count(*) from s_tenant.tenant where id = '" + TENANT + "' and metadata like '%enc:v1:%'")).isEqualTo("0");
        for (String[] where : new String[][]{{"s_iam.identity_provider", "client_secret", idp}, {"s_iam.identity", "secret", identity},
                {"s_system.secret", "data", secret}, {"s_system.infrastructure", "target", infra}, {"s_system.device", "target", device},
                {"s_system.infrastructure", "metadata", infraMeta}, {"s_system.infrastructure_tenant_configuration", "metadata", config}}) {
            assertThat(FullContext.queryString("select " + where[1] + " from " + where[0] + " where id = '" + where[2] + "'"))
                    .as(where[0]).contains("enc:v2:" + newKid + ":").doesNotContain("enc:v2:" + oldKid).doesNotContain("enc:v1:");
        }

        // The new root ALONE opens everything, to the original plaintext.
        TenantSecretStore fresh = store(NEW_ROOT);
        String metadata = FullContext.queryString("select metadata from s_tenant.tenant where id = '" + TENANT + "'");
        tools.jackson.databind.JsonNode node = new tools.jackson.databind.ObjectMapper().readTree(metadata);
        assertThat(fresh.open(tenant, "agent-client-secret", node.get("agent-client-secret").asString())).isEqualTo("clair-agent");
        assertThat(fresh.open(tenant, "proxy-client-secret", node.get("proxy-client-secret").asString())).isEqualTo("clair-proxy");
        assertThat(node.get("realm").asString()).isEqualTo("rot");
        assertThat(fresh.open(tenant, "identity-provider:" + idp + ":client_secret",
                FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + idp + "'"))).isEqualTo("clair-idp");
        assertThat(fresh.open(tenant, "identity:" + identity,
                FullContext.queryString("select secret from s_iam.identity where id = '" + identity + "'"))).isEqualTo("clair-identity");
        assertThat(fresh.open(tenant, "secret/" + secret,
                FullContext.queryString("select data from s_system.secret where id = '" + secret + "'"))).isEqualTo("clair-secret");
        String target = FullContext.queryString("select target from s_system.infrastructure where id = '" + infra + "'");
        assertThat(fresh.open(tenant, "kubeconfig:infrastructure:" + infra,
                new tools.jackson.databind.ObjectMapper().readTree(target).get("kubeconfig").asString())).isEqualTo("clair-kube-infra");

        String infraMetadata = FullContext.queryString("select metadata from s_system.infrastructure where id = '" + infraMeta + "'");
        assertThat(fresh.open(platform, "infrastructure:" + infraMeta + ":metadata:custom-blob-storage-access-secret",
                new tools.jackson.databind.ObjectMapper().readTree(infraMetadata).get("custom-blob-storage-access-secret").asString())).isEqualTo("clair-s3");

        String configMetadata = FullContext.queryString("select metadata from s_system.infrastructure_tenant_configuration where id = '" + config + "'");
        assertThat(fresh.open(tenant, "infrastructure-tenant-configuration:" + config + ":metadata:peering-password",
                new tools.jackson.databind.ObjectMapper().readTree(configMetadata).get("peering-password").asString())).isEqualTo("clair-peering");

        // Replaying rewrites nothing of this tenant.
        String idpValue = FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + idp + "'");
        rotation(rotating).rotate().block();
        assertThat(FullContext.queryString("select client_secret from s_iam.identity_provider where id = '" + idp + "'")).isEqualTo(idpValue);
    }

    @Test
    @DisplayName("an unreadable value (unknown root) is counted as failed, the rotation continues")
    void anUnreadableValueIsCountedNotBlocking() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String broken = "rot-secret-broken-" + suffix, fine = "rot-secret-sain-" + suffix;
        EncryptedMetadataTenantSecretStore unknown = new EncryptedMetadataTenantSecretStore("root-unknown-" + UUID.randomUUID());
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        insert("s_system.secret", broken, Map.of("tenant_id", TENANT, "data", unknown.seal(tenant(), "secret/" + broken, "x")));
        insert("s_system.secret", fine, Map.of("tenant_id", TENANT, "data", old.seal(tenant(), "secret/" + fine, "sain")));
        TenantSecretsRotation.Report report = rotation(store(NEW_ROOT, OLD_ROOT)).rotate().block();
        assertThat(report.failed()).isGreaterThanOrEqualTo(1);
        assertThat(report.complete()).isFalse();
        assertThat(store(NEW_ROOT).open(tenant(), "secret/" + fine,
                FullContext.queryString("select data from s_system.secret where id = '" + fine + "'"))).isEqualTo("sain");
    }

    /** A module that keeps one sealed value. */
    static final class ModuleValue implements SealedValueOwner {
        final AtomicReference<String> stored = new AtomicReference<>();
        final AtomicInteger writes = new AtomicInteger();

        @Override
        public Flux<SealedValue> sealedValues() {
            return Flux.just(new SealedValue(TENANT, "module-key", "s_module.thing 1", this.stored.get()));
        }

        @Override
        public Mono<Boolean> replace(SealedValue value, String resealed) {
            return Mono.fromSupplier(() -> {
                this.writes.incrementAndGet();
                return this.stored.compareAndSet(value.sealed(), resealed);
            });
        }
    }

    @Test
    @DisplayName("ADR 0130: the value sealed by an add-on module is taken over too, once; the state alone writes nothing")
    void theValuesOfAModuleAreRotated() {
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        ModuleValue module = new ModuleValue();
        module.stored.set(old.seal(tenant(), "module-key", "clair-module"));
        TenantSecretStore rotating = store(NEW_ROOT, OLD_ROOT);

        assertThat(rotation(rotating, module).status().block().valuesByKeyId()).containsKey(old.currentKeyId());
        assertThat(module.writes).hasValue(0);

        rotation(rotating, module).rotate().block();
        assertThat(store(NEW_ROOT).open(tenant(), "module-key", module.stored.get())).isEqualTo("clair-module");

        rotation(rotating, module).rotate().block();
        assertThat(module.writes).as("the second pass has nothing to do").hasValue(1);
    }

    @Test
    @DisplayName("ADR 0130: a module that cannot read or write its values keeps the rotation incomplete, and stops nothing")
    void aModuleThatFailsKeepsTheRotationIncomplete() {
        ModuleValue fine = new ModuleValue();
        fine.stored.set(new EncryptedMetadataTenantSecretStore(OLD_ROOT).seal(tenant(), "module-key", "clair-module"));
        String other = fine.stored.get();
        SealedValueOwner unreadable = new SealedValueOwner() {
            @Override
            public Flux<SealedValue> sealedValues() {
                throw new IllegalStateException("its table cannot be read");
            }

            @Override
            public Mono<Boolean> replace(SealedValue value, String resealed) {
                return Mono.just(false);
            }
        };
        AtomicInteger tried = new AtomicInteger();
        SealedValueOwner readOnly = new SealedValueOwner() {
            @Override
            public Flux<SealedValue> sealedValues() {
                return Flux.just(new SealedValue(TENANT, "module-key", "s_module.other 1", other),
                        new SealedValue(TENANT, "module-key", "s_module.other 2", other));
            }

            @Override
            public Mono<Boolean> replace(SealedValue value, String resealed) {
                tried.incrementAndGet();
                return Mono.error(new IllegalStateException("its table cannot be written"));
            }
        };
        long without = rotation(store(NEW_ROOT, OLD_ROOT)).rotate().block().failed();

        TenantSecretsRotation.Report report = rotation(store(NEW_ROOT, OLD_ROOT), unreadable, readOnly, fine).rotate().block();

        assertThat(tried).as("a value that fails does not hide the next one").hasValue(2);
        assertThat(report.failed()).isEqualTo(without + 3);
        assertThat(report.complete()).isFalse();
        assertThat(store(NEW_ROOT).open(tenant(), "module-key", fine.stored.get())).isEqualTo("clair-module");
    }

    @Test
    @DisplayName("GET and POST /secrets-rotation: platform administrator only (403 for a Tenant Administrator)")
    void theRoutesArePlatformOnly() {
        FullContext.seedTwoTenants();
        this.client.get().uri("/api/v1/secrets-rotation")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
        this.client.post().uri("/api/v1/secrets-rotation")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .exchange().expectStatus().isEqualTo(HttpStatus.FORBIDDEN);
        this.client.get().uri("/api/v1/secrets-rotation")
                .header("Authorization", "Bearer " + FullContext.platformAdminToken())
                .header("X-Tenant", "graal-admin")
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.current_key_id").isNotEmpty()
                .jsonPath("$.values_by_key_id").exists();
    }

    /** A value in the v1 FORMAT (from before the envelope), sealed under the root of {@code store}. */
    static String sealV1(EncryptedMetadataTenantSecretStore store, Tenant tenant, String key, String clear) {
        try {
            java.lang.reflect.Method method = EncryptedMetadataTenantSecretStore.class.getDeclaredMethod("sealV1", Tenant.class, String.class, String.class);
            method.setAccessible(true);
            return (String) method.invoke(store, tenant, key, clear);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
