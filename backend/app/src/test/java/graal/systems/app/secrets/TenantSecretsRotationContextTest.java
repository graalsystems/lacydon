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
import graal.systems.billing.domain.InvoiceSigningKeys;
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
 * Values sealed under the OLD root (formats {@code v1} and {@code v2}) are placed in the
 * sealed locations of graal; the rotation, with the new root current and the old one as
 * previous, takes them all over; a store that knows ONLY the new root opens them, to the
 * original plaintext; a second pass rewrites nothing; an unreadable value is counted, not blocking.
 */
class TenantSecretsRotationContextTest extends FullContextTest {

    static final String OLD_ROOT = "old-root-" + UUID.randomUUID();
    static final String NEW_ROOT = "new-root-" + UUID.randomUUID();
    static final String TENANT = "rot-tenant";

    static final String PLATFORM = graal.systems.core.SharedConstants.ADMIN_TENANT;
    /** The root of the running application ({@code FullContext}). */
    static final String APP_ROOT = "full-context-test-salt";
    static final java.util.regex.Pattern SEALED = java.util.regex.Pattern.compile("enc:v2:[0-9a-f]+:[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+");

    final List<String[]> created = new ArrayList<>();
    final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();

    @AfterEach
    void clean() {
        for (String[] row : this.created) {
            FullContext.sql("delete from " + row[0] + " where " + row[2] + " = '" + row[1] + "'");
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
                beans.getBeanProvider(LeaderElection.class), beans.getBeanProvider(SealedValueOwner.class),
                beans.getBeanProvider(ServingKeysRotation.class), false);
    }

    static Tenant tenant() {
        return tenant(TENANT);
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    /** Inserts a row, filling each NOT NULL column without a default with a value of its type. */
    void insert(String table, String id, Map<String, String> values) throws Exception {
        insert(table, "id", id, values);
    }

    void insert(String table, String idColumn, String id, Map<String, String> values) throws Exception {
        String[] parts = table.split("\\.");
        List<String> columns = new ArrayList<>(values.keySet());
        List<String> literals = new ArrayList<>();
        values.values().forEach(v -> literals.add(v == null ? "null" : "'" + v.replace("'", "''") + "'"));
        try (Connection c = FullContext.connection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select column_name, data_type from information_schema.columns where table_schema = '"
                     + parts[0] + "' and table_name = '" + parts[1].replace("\"", "") + "' and is_nullable = 'NO' and column_default is null")) {
            while (rs.next()) {
                String column = rs.getString(1);
                if (columns.contains(column) || column.equals(idColumn)) {
                    continue;
                }
                String type = rs.getString(2);
                columns.add(column);
                literals.add(type.contains("timestamp") ? "now()" : type.equals("boolean") ? "false"
                        : type.contains("int") || type.equals("numeric") || type.equals("bigint") ? "0"
                        : type.contains("json") ? "'{}'" : "'rot'");
            }
        }
        columns.addFirst(idColumn);
        literals.addFirst("'" + id + "'");
        FullContext.sql("insert into " + table + "(" + String.join(", ", columns.stream().map(c -> "\"" + c + "\"").toList())
                + ") values (" + String.join(", ", literals) + ")");
        this.created.add(new String[]{table, id, idColumn});
    }

    @Test
    @DisplayName("the first sealed locations are taken over under the new root, and open WITHOUT the old one")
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

    /** One sealed value of a row: where it is, who seals it, under which key, and its clear text. */
    record Seeded(String table, String column, String idColumn, String id, String path, String tenantId, String key, String clear) {
    }

    String stored(Seeded value) {
        String raw = FullContext.queryString("select " + value.column() + " from " + value.table() + " where " + value.idColumn() + " = '" + value.id() + "'");
        if (value.path() == null) {
            return raw;
        }
        tools.jackson.databind.JsonNode node = this.json.readTree(raw);
        for (String part : value.path().split("\\.")) {
            node = node.path(part);
        }
        return node.asString();
    }

    @Test
    @DisplayName("every other kind of sealed value is counted, taken over, and opens WITHOUT the old root")
    void everyFeatureValueIsRotated() throws Exception {
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        List<Seeded> values = new ArrayList<>();
        Map<String[], String> documents = new java.util.LinkedHashMap<>();
        for (boolean v1 : new boolean[]{true, false}) {
            String s = (v1 ? "v1-" : "v2-") + UUID.randomUUID().toString().substring(0, 8);
            java.util.function.Function<Seeded, String> seal = value -> v1
                    ? sealV1(old, tenant(value.tenantId()), value.key(), value.clear())
                    : old.seal(tenant(value.tenantId()), value.key(), value.clear());

            Seeded mandate = new Seeded("s_billing.sepa_mandate", "iban", "reference", "ROT" + s, null, TENANT, "sepa-mandate:ROT" + s + ":iban", "clair-iban");
            insert(mandate.table(), "reference", mandate.id(), Map.of("tenant_id", TENANT, "status", "active", "iban", seal.apply(mandate)));
            Seeded signing = new Seeded("s_billing.signing_key", "private_key", "id", "rot-key-" + s, null, InvoiceSigningKeys.SEALING_CONTEXT, "signing-key:rot-key-" + s, "clair-signing");
            insert(signing.table(), signing.id(), Map.of("private_key", seal.apply(signing)));
            // Not moved yet from the name of the versions up to 0.2.2.
            Seeded former = new Seeded("s_billing.signing_key", "private_key", "id", "rot-former-" + s, null, "graal-billing-signing", "signing-key:rot-former-" + s, "clair-former");
            insert(former.table(), former.id(), Map.of("private_key", seal.apply(former)));
            Seeded llm = new Seeded("s_ai.llm_provider", "api_key", "id", "rot-llm-" + s, null, TENANT, "llm-provider:rot-llm-" + s + ":api_key", "clair-llm");
            insert(llm.table(), llm.id(), Map.of("tenant_id", TENANT, "name", llm.id(), "api_key", seal.apply(llm)));
            Seeded approval = new Seeded("s_ai.agent_approval", "body_sealed", "id", "rot-appr-" + s, null, TENANT, "agent-approval:rot-appr-" + s + ":body", "clair-body");
            insert(approval.table(), approval.id(), Map.of("tenant_id", TENANT, "status", "pending", "body_sealed", seal.apply(approval)));
            Seeded trigger = new Seeded("s_system.run_trigger", "secret", "id", "rot-trg-" + s, null, TENANT, "trigger:rot-trg-" + s + ":secret", "clair-trigger");
            insert(trigger.table(), trigger.id(), Map.of("tenant_id", TENANT, "name", trigger.id(), "type", "webhook", "secret", seal.apply(trigger)));
            Seeded notification = new Seeded("s_system.notification_secret", "secret", "id", "rot-ntf-" + s, null, TENANT, "notification:rot-ntf-" + s + ":secret", "clair-hook");
            insert(notification.table(), notification.id(), Map.of("tenant_id", TENANT, "secret", seal.apply(notification)));
            Seeded store = new Seeded("s_system.secret_store", "credentials", "id", "rot-store-" + s, null, "rot-store-tenant-" + s,
                    "secret-store:rot-store-tenant-" + s + ":credentials", "clair-credentials");
            insert(store.table(), store.id(), Map.of("tenant_id", store.tenantId(), "provider", "vault", "credentials", seal.apply(store)));
            values.addAll(List.of(mandate, signing, former, llm, approval, trigger, notification, store));

            // Documents: unknown fields, numbers, order and nulls stay as written.
            Seeded git = new Seeded("s_system.job", "options", "id", "rot-job-" + s, "repository.password", TENANT, "job:rot-job-" + s + ":git-password", "clair-git");
            String options = "{\"zz\":null,\"type\":\"dlt\",\"ratio\":1.50,\"repository\":{\"url\":\"https://git.example.com/a.git\",\"password\":\""
                    + seal.apply(git) + "\",\"path\":null},  \"a\":[3,2,1]}";
            insert(git.table(), git.id(), Map.of("tenant_id", TENANT, "options", options));
            documents.put(new String[]{git.table(), "options", git.id()}, options);
            values.add(git);

            String ticketId = "rot-ticket-" + s;
            Seeded password = new Seeded("s_support.ticket", "details", "id", ticketId, "contact.password", PLATFORM, "subscription:contact:password", "clair-password");
            Seeded iban = new Seeded("s_support.ticket", "details", "id", ticketId, "payment_method.metadata.sepa_sealed_iban", PLATFORM,
                    "subscription:sepa-mandate:iban", "clair-signup-iban");
            String details = "{\"type\":\"subscription\",\"zz\":null,\"n\":1.50,\"contact\":{\"password\":\"" + seal.apply(password)
                    + "\",\"email\":\"a@graal.test\"},\"payment_method\":{\"metadata\":{\"sepa_sealed_iban\":\"" + seal.apply(iban) + "\",\"b\":2}}}";
            insert("s_support.ticket", ticketId, Map.of("tenant_id", PLATFORM, "status", "open", "details", details));
            documents.put(new String[]{"s_support.ticket", "details", ticketId}, details);
            values.add(password);
            values.add(iban);
        }
        List<String> before = values.stream().map(this::stored).toList();

        // The old root already removed: these values are unreadable, and the report says so.
        TenantSecretsRotation.Report removed = rotation(store(NEW_ROOT)).rotate().block();
        assertThat(removed.complete()).isFalse();
        assertThat(removed.failed()).isGreaterThanOrEqualTo(values.size());

        // The old root put back.
        TenantSecretStore rotating = store(NEW_ROOT, OLD_ROOT);
        rotation(rotating).rotate().block();

        TenantSecretStore fresh = store(NEW_ROOT);
        String newKid = ((RoutingTenantSecretStore) rotating).currentKeyId();
        org.assertj.core.api.SoftAssertions softly = new org.assertj.core.api.SoftAssertions();
        for (int i = 0; i < values.size(); i++) {
            Seeded value = values.get(i);
            String stored = stored(value);
            softly.assertThat(stored).as("%s %s %s", value.table(), value.id(), value.path()).startsWith("enc:v2:" + newKid + ":");
            if (stored.startsWith("enc:v2:" + newKid + ":")) {
                softly.assertThat(fresh.open(tenant(value.tenantId()), value.key(), stored)).isEqualTo(value.clear());
            }
        }
        softly.assertAll();

        // Nothing but the sealed texts changed in the documents.
        documents.forEach((where, original) -> {
            String expected = original;
            for (int i = 0; i < values.size(); i++) {
                if (values.get(i).id().equals(where[2])) {
                    expected = expected.replace(before.get(i), stored(values.get(i)));
                }
            }
            assertThat(FullContext.queryString("select " + where[1] + " from " + where[0] + " where id = '" + where[2] + "'")).isEqualTo(expected);
        });

        // Replaying rewrites nothing.
        List<String> after = values.stream().map(this::stored).toList();
        rotation(rotating).rotate().block();
        assertThat(values.stream().map(this::stored).toList()).isEqualTo(after);
    }

    @Test
    @DisplayName("a row changed between its read and its write is not counted as done: the pass is incomplete, the next one finishes")
    void aLostWriteLeavesTheRotationIncomplete() throws Exception {
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String tenantId = "rot-lost-" + suffix, job = "rot-job-" + suffix, infra = "rot-infra-" + suffix;
        Tenant tenant = tenant(tenantId);
        String metadataKey = "infrastructure:" + infra + ":metadata:custom-blob-storage-access-secret";
        insert("s_tenant.tenant", tenantId, Map.of("name", tenantId, "email", "rot@graal.test", "metadata",
                "{\"agent-client-secret\":\"" + old.seal(tenant, "agent-client-secret", "clair-agent") + "\",\"realm\":\"rot\"}"));
        insert("s_system.job", job, Map.of("tenant_id", tenantId, "options",
                "{\"repository\":{\"password\":\"" + old.seal(tenant, "job:" + job + ":git-password", "clair-git") + "\"},\"v\":\"a\"}"));
        insert("s_system.infrastructure", infra, Map.of("tenant_id", tenantId, "type", "private", "metadata",
                "{\"custom-blob-storage-access-secret\":\"" + old.seal(tenant, metadataKey, "clair-s3") + "\",\"v\":\"a\"}"));

        // What a concurrent write does to each row: the sealed text stays, the row is no longer the one that was read.
        Map<String, String> meanwhile = Map.of(
                "agent-client-secret", "update s_tenant.tenant set metadata = replace(metadata, '\"rot\"', '\"new\"') where id = '" + tenantId + "'",
                "job:" + job + ":git-password", "update s_system.job set options = replace(options, '\"v\":\"a\"', '\"v\":\"b\"') where id = '" + job + "'",
                metadataKey, "update s_system.infrastructure set metadata = replace(metadata, '\"v\":\"a\"', '\"v\":\"b\"') where id = '" + infra + "'");
        TenantSecretStore rotating = org.mockito.Mockito.spy((RoutingTenantSecretStore) store(APP_ROOT, OLD_ROOT));
        java.util.Set<String> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();
        pending.addAll(meanwhile.keySet());
        org.mockito.Mockito.doAnswer(call -> {
            String key = call.getArgument(1);
            if (pending.remove(key)) {
                FullContext.sql(meanwhile.get(key));
            }
            return call.callRealMethod();
        }).when(rotating).reseal(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());

        TenantSecretsRotation.Report lost = rotation(rotating).rotate().block();
        assertThat(pending).isEmpty();
        assertThat(lost.failed()).isEqualTo(3);
        assertThat(lost.complete()).isFalse();

        TenantSecretsRotation.Report again = rotation(rotating).rotate().block();
        assertThat(again.failed()).isZero();
        assertThat(again.resealed()).isEqualTo(3);
        assertThat(again.complete()).isTrue();
    }

    @Test
    @DisplayName("a module that writes no row leaves the rotation incomplete; the next pass takes the value over")
    void aModuleWriteThatLostLeavesTheRotationIncomplete() {
        EncryptedMetadataTenantSecretStore old = new EncryptedMetadataTenantSecretStore(OLD_ROOT);
        AtomicReference<String> row = new AtomicReference<>(old.seal(tenant(), "module:key", "clair-module"));
        AtomicInteger writes = new AtomicInteger();
        SealedValueOwner module = new SealedValueOwner() {
            @Override
            public Flux<SealedValue> sealedValues() {
                return Flux.defer(() -> Flux.just(new SealedValue(TENANT, "module:key", "module.table row-1", row.get())));
            }

            @Override
            public Mono<Boolean> replace(SealedValue value, String resealed) {
                return writes.incrementAndGet() == 1 ? Mono.just(false) : Mono.fromSupplier(() -> row.compareAndSet(value.sealed(), resealed));
            }
        };
        TenantSecretStore rotating = store(APP_ROOT, OLD_ROOT);

        TenantSecretsRotation.Report lost = rotation(rotating, module).rotate().block();
        assertThat(lost.failed()).isEqualTo(1);
        assertThat(lost.complete()).isFalse();

        TenantSecretsRotation.Report again = rotation(rotating, module).rotate().block();
        assertThat(again.failed()).isZero();
        assertThat(again.complete()).isTrue();
    }

    private org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec rotate(String token, String tenantId) {
        return this.client.post().uri("/api/v1/secrets-rotation").header("Authorization", "Bearer " + token)
                .header("X-Tenant", tenantId).accept(org.springframework.http.MediaType.ALL).exchange();
    }

    @Test
    @DisplayName("POST while a pass runs: 409 SECRETS_ROTATION_RUNNING, and 200 once it is over")
    void aSecondRotationIsRefusedWhileOneRuns() throws Exception {
        String admin = FullContext.platformAdminToken();
        TenantSecretsRotation running = this.context.getBean(TenantSecretsRotation.class);
        java.util.concurrent.CompletableFuture<TenantSecretsRotation.Report> first;
        // The lock holds the first pass where it reads this table.
        try (Connection lock = FullContext.connection(); Statement statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute("lock table s_system.run_trigger in access exclusive mode");
            first = running.rotate().toFuture();
            try {
                rotate(admin, PLATFORM).expectStatus().isEqualTo(HttpStatus.CONFLICT)
                        .expectBody().jsonPath("$.code").isEqualTo("SECRETS_ROTATION_RUNNING");
            } finally {
                lock.rollback();
            }
        }
        first.get(1, java.util.concurrent.TimeUnit.MINUTES);
        rotate(admin, PLATFORM).expectStatus().isOk();
    }

    @Test
    @DisplayName("a POST answered 403 runs nothing and does not keep the next one waiting")
    void aRefusedCallLeavesNoPassRunning() throws Exception {
        FullContext.seedTwoTenants();
        graal.systems.app.rbac.RealResources.reseed();
        rotate(FullContext.userToken(FullContext.REALM_A, "sub-a"), FullContext.TENANT_A).expectStatus().isForbidden();

        rotate(FullContext.platformAdminToken(), PLATFORM).expectStatus().isOk();
    }

    private org.springframework.test.web.reactive.server.EntityExchangeResult<String> post(String uri, String token, String tenantId,
                                                                                         String type, Object body) {
        org.springframework.http.MediaType media = org.springframework.http.MediaType.parseMediaType(type);
        return this.client.post().uri(uri).header("Authorization", "Bearer " + token).header("X-Tenant", tenantId)
                .accept(org.springframework.http.MediaType.ALL).contentType(media).bodyValue(body)
                .exchange().expectBody(String.class).returnResult();
    }

    private tools.jackson.databind.JsonNode created(org.springframework.test.web.reactive.server.EntityExchangeResult<String> result) {
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isIn(200, 201);
        return this.json.readTree(result.getResponseBody());
    }

    /** As if the row had been written when the root was {@link #OLD_ROOT}: re-wrapping needs no key name. */
    private void writtenUnderTheOldRoot(String table, String column, String idColumn, String id, String tenantId) {
        String where = " where " + idColumn + " = '" + id + "'";
        String raw = FullContext.queryString("select " + column + " from " + table + where);
        java.util.regex.Matcher matcher = SEALED.matcher(raw);
        TenantSecretStore back = store(OLD_ROOT, APP_ROOT);
        String moved = matcher.replaceAll(m -> java.util.regex.Matcher.quoteReplacement(back.reseal(tenant(tenantId), "unused", m.group())));
        assertThat(moved).as(table + " carries a sealed value").isNotEqualTo(raw);
        FullContext.sql("update " + table + " set " + column + " = '" + moved.replace("'", "''") + "'" + where);
    }

    @Test
    @DisplayName("values created through the API work after a rotation, with the new root alone")
    void valuesCreatedByTheFeaturesAreUsableAfterARotation() throws Exception {
        FullContext.seedTwoTenants();
        graal.systems.app.rbac.RealResources.reseed();
        String a = FullContext.TENANT_A;
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        String suffix = UUID.randomUUID().toString().substring(0, 8);

        String provider = created(post("/api/v1/llm/providers", alice, a, "application/json",
                Map.of("name", "rot-" + suffix, "kind", "vllm", "base_url", "http://127.0.0.1:9/v1", "api_key", "clair-upstream"))).get("id").asString();
        this.created.add(new String[]{"s_ai.llm_provider", provider, "id"});

        tools.jackson.databind.JsonNode trigger = created(post("/api/v1/projects/c7-project-a/triggers", alice, a, "application/json",
                "{\"name\":\"rot-" + suffix + "\",\"type\":\"webhook\",\"target_kind\":\"job\",\"target_id\":\"bal-job\","
                        + "\"infrastructure_id\":\"bal-infrastructure\"}"));
        String triggerId = trigger.get("id").asString();
        this.created.add(new String[]{"s_system.run_trigger", triggerId, "id"});

        String reference = created(post("/api/v1/stripe/create-setup-intent", alice, a, "application/json", "{}"))
                .get("mandate_reference").asString();
        this.created.add(new String[]{"s_billing.sepa_mandate", reference, "reference"});
        String paymentMethod = "application/vnd.graal.systems.v1.paymentmethod+json";
        String card = created(post("/api/v1/paymentmethods", alice, a, paymentMethod,
                "{\"details\":{\"type\":\"sepa\",\"iban\":\"FR1420041010050500013M02606\",\"holder_name\":\"Rot\"},\"remote_payment_method_id\":\""
                        + reference + "\"}")).get("id").asString();
        this.created.add(new String[]{"s_billing.payment_method", card, "id"});

        String ticket = created(post("/api/v1/tickets", FullContext.platformAdminToken(), PLATFORM,
                "application/vnd.graal.systems.v1.ticket+json",
                "{\"title\":\"rot-" + suffix + "\",\"description\":\"rotation\",\"details\":{\"type\":\"subscription\","
                        + "\"company\":{\"name\":\"rot\"},\"contact\":{\"email\":\"rot@graal.test\",\"password\":\"clair-password\"},"
                        + "\"payment_method\":{\"details\":{\"type\":\"sepa\",\"iban\":\"FR1420041010050500013M02606\",\"holder_name\":\"Rot\"}}}}"))
                .get("id").asString();
        this.created.add(new String[]{"s_support.ticket", ticket, "id"});

        String instanceType = "rot-s-" + suffix;
        insert("s_system.instance_type", instanceType, Map.of("cpus", "1", "family", "rot", "generation", "1", "gpus", "0",
                "memory", "2048MB", "storage", "10240MB"));
        tools.jackson.databind.JsonNode job = created(post("/api/v1/projects/c7-project-a/jobs", alice, a,
                "application/vnd.graal.systems.v1.job+json",
                "{\"name\":\"rot-" + suffix + "\",\"options\":{\"type\":\"dlt\",\"instance_type\":\"" + instanceType + "\",\"module\":\"pipeline\",\"repository\":{\"type\":\"git\","
                        + "\"url\":\"https://git.example.com/a/b.git\",\"password\":\"clair-git\"}},"
                        + "\"notifications\":{\"on_failure\":[{\"type\":\"webhook\",\"url\":\"https://hooks.example.com/a\"}]}}"));
        String jobId = job.get("id").asString();
        this.created.add(new String[]{"s_system.job", jobId, "id"});
        String notification = FullContext.queryString("select id from s_system.notification_secret where source_id = '" + jobId + "'");
        this.created.add(new String[]{"s_system.notification_secret", notification, "id"});

        writtenUnderTheOldRoot("s_system.job", "options", "id", jobId, a);
        writtenUnderTheOldRoot("s_system.notification_secret", "secret", "id", notification, a);
        writtenUnderTheOldRoot("s_ai.llm_provider", "api_key", "id", provider, a);
        writtenUnderTheOldRoot("s_system.run_trigger", "secret", "id", triggerId, a);
        writtenUnderTheOldRoot("s_billing.sepa_mandate", "iban", "reference", reference, a);
        writtenUnderTheOldRoot("s_support.ticket", "details", "id", ticket, PLATFORM);

        rotation(store(APP_ROOT, OLD_ROOT)).rotate().block();

        // The application knows only the new root.
        String apiKey = FullContext.queryString("select api_key from s_ai.llm_provider where id = '" + provider + "'");
        assertThat(this.context.getBean(TenantSecretStore.class).open(tenant(a), "llm-provider:" + provider + ":api_key", apiKey))
                .isEqualTo("clair-upstream");

        byte[] body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String ts = String.valueOf(java.time.Instant.now().getEpochSecond());
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(trigger.get("secret").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        this.client.post().uri("/api/v1/triggers/" + triggerId + "/hooks").header("X-Graal-Timestamp", ts)
                .header("X-Graal-Signature", "sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(body)))
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue(body)
                .exchange().expectStatus().isEqualTo(HttpStatus.ACCEPTED);

        assertThat(this.context.getBean(graal.systems.billing.adapter.SepaMandateRepositoryAdapter.class)
                .findActiveMandate(tenant(a), reference).block().iban()).isEqualTo("FR1420041010050500013M02606");

        TenantSecretStore vault = this.context.getBean(TenantSecretStore.class);
        tools.jackson.databind.JsonNode options = this.json.readTree(
                FullContext.queryString("select options from s_system.job where id = '" + jobId + "'"));
        // The call a launch makes, and the one a delivery makes.
        assertThat(vault.open(tenant(a), graal.systems.system.GitRepositories.passwordKey(jobId),
                options.path("repository").path("password").asString())).isEqualTo("clair-git");
        assertThat(this.context.getBean(graal.systems.system.domain.notifications.NotificationSecrets.class)
                .open(tenant(a), notification).block()).isEqualTo(job.at("/notifications/on_failure/0/secret").asString());

        tools.jackson.databind.JsonNode details = this.json.readTree(
                FullContext.queryString("select details from s_support.ticket where id = '" + ticket + "'"));
        assertThat(graal.systems.support.SubscriptionTicketSecrets.openPassword(vault, details.path("contact").path("password").asString()))
                .isEqualTo("clair-password");
        assertThat(vault.open(tenant(PLATFORM), "subscription:sepa-mandate:iban",
                details.path("payment_method").path("metadata").path("sepa_sealed_iban").asString())).isEqualTo("FR1420041010050500013M02606");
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
