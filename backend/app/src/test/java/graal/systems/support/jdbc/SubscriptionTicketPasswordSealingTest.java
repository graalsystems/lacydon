package graal.systems.support.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.support.SubscriptionTicketSecrets;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The subscription tickets written BEFORE 2026-10-19 carry the contact's password in plaintext:
 * {@link SubscriptionTicketPasswordSealing} seals them at startup, against a real PostgreSQL migrated by
 * Liquibase. The sealed password reopens to the original plaintext; an already sealed one, a ticket without a
 * password and a ticket of another shape are not touched; a second pass rewrites nothing.
 */
class SubscriptionTicketPasswordSealingTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static ReplicaTestDatabase db;
    private final TenantSecretStore secrets = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("ticket_password_sealing");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static void insert(String id, String details) throws Exception {
        db.execute("insert into s_support.ticket (id, tenant_id, title, status, description, details, created, updated) values ('"
                + id + "', 'graal-admin', 'Subscription', 'OPEN', null, '" + details.replace("'", "''") + "', now(), now())");
    }

    private static String details(String id) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select details from s_support.ticket where id = '" + id + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("old ticket with a clear-text password: sealed in the database, can be reopened; the rest intact; idempotent")
    void legacyPlaintextPasswordsAreSealed() throws Exception {
        String sealedBefore = SubscriptionTicketSecrets.sealPassword(this.secrets, "already-sealed");
        insert("t-clair", """
                {"type":"subscription","support_plan":"basic","contact":{"email":"claire@energie.test","first_name":"Claire","password":"not-a-real-one"},"payment_method":{"details":{"type":"trial"}}}""");
        insert("t-sealed", "{\"type\":\"subscription\",\"contact\":{\"email\":\"b@energie.test\",\"password\":\"" + sealedBefore + "\"}}");
        insert("t-without", "{\"type\":\"subscription\",\"contact\":{\"email\":\"c@energie.test\",\"password\":null}}");
        insert("t-issue", "{\"type\":\"issue\",\"password\":\"not-a-contact\"}");
        String untouchedSealed = details("t-sealed");
        String untouchedWithout = details("t-without");
        String untouchedIssue = details("t-issue");

        SubscriptionTicketPasswordSealing sealing = new SubscriptionTicketPasswordSealing(db.newDatabaseClient(),
                new StaticListableBeanFactory(Map.of("secrets", this.secrets)).getBeanProvider(TenantSecretStore.class));

        assertThat(sealing.sealPlaintextPasswords().block()).isEqualTo(1L);

        String after = details("t-clair");
        assertThat(after).doesNotContain("not-a-real-one");
        JsonNode root = JSON.readTree(after);
        String stored = root.get("contact").get("password").asString();
        assertThat(this.secrets.isSealed(stored)).isTrue();
        assertThat(SubscriptionTicketSecrets.openPassword(this.secrets, stored)).isEqualTo("not-a-real-one");
        assertThat(root.get("contact").get("email").asString()).isEqualTo("claire@energie.test");
        assertThat(root.get("payment_method").get("details").get("type").asString()).isEqualTo("trial");
        assertThat(details("t-sealed")).isEqualTo(untouchedSealed);
        assertThat(details("t-without")).isEqualTo(untouchedWithout);
        assertThat(details("t-issue")).isEqualTo(untouchedIssue);

        assertThat(sealing.sealPlaintextPasswords().block()).as("second pass: nothing to rewrite").isZero();
        assertThat(details("t-clair")).isEqualTo(after);
    }

    @Test
    @DisplayName("without a vault (module off): does nothing")
    void withoutStoreNothingHappens() {
        SubscriptionTicketPasswordSealing sealing = new SubscriptionTicketPasswordSealing(db.newDatabaseClient(),
                new StaticListableBeanFactory().getBeanProvider(TenantSecretStore.class));
        assertThat(sealing.sealPlaintextPasswords().block()).isZero();
    }

    @Test
    @DisplayName("unreadable JSON: left as is, without error")
    void unreadableJsonIsLeftAlone() {
        assertThat(SubscriptionTicketPasswordSealing.sealDetails(this.secrets, "{not json \"password\"")).isNull();
        assertThat(SubscriptionTicketPasswordSealing.sealDetails(this.secrets, null)).isNull();
    }
}
