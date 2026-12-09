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
 * Les tickets d'abonnement écrits AVANT le 2026-10-19 portent le mot de passe du contact en clair :
 * {@link SubscriptionTicketPasswordSealing} les scelle au démarrage, contre un vrai PostgreSQL migré par
 * Liquibase. Le mot de passe scellé se rouvre au clair d'origine ; un déjà scellé, un ticket sans mot de
 * passe et un ticket d'une autre forme ne sont pas touchés ; un second passage ne réécrit rien.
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
                + id + "', 'graal-admin', 'Abonnement', 'OPEN', null, '" + details.replace("'", "''") + "', now(), now())");
    }

    private static String details(String id) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select details from s_support.ticket where id = '" + id + "'")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("ancien ticket au mot de passe en clair : scellé en base, rouvrable ; le reste intact ; idempotent")
    void legacyPlaintextPasswordsAreSealed() throws Exception {
        String sealedBefore = SubscriptionTicketSecrets.sealPassword(this.secrets, "deja-scelle");
        insert("t-clair", """
                {"type":"subscription","support_plan":"basic","contact":{"email":"claire@energie.test","first_name":"Claire","password":"pas-un-vrai"},"payment_method":{"details":{"type":"trial"}}}""");
        insert("t-scelle", "{\"type\":\"subscription\",\"contact\":{\"email\":\"b@energie.test\",\"password\":\"" + sealedBefore + "\"}}");
        insert("t-sans", "{\"type\":\"subscription\",\"contact\":{\"email\":\"c@energie.test\",\"password\":null}}");
        insert("t-issue", "{\"type\":\"issue\",\"password\":\"pas-un-contact\"}");
        String untouchedSealed = details("t-scelle");
        String untouchedWithout = details("t-sans");
        String untouchedIssue = details("t-issue");

        SubscriptionTicketPasswordSealing sealing = new SubscriptionTicketPasswordSealing(db.newDatabaseClient(),
                new StaticListableBeanFactory(Map.of("secrets", this.secrets)).getBeanProvider(TenantSecretStore.class));

        assertThat(sealing.sealPlaintextPasswords().block()).isEqualTo(1L);

        String after = details("t-clair");
        assertThat(after).doesNotContain("pas-un-vrai");
        JsonNode root = JSON.readTree(after);
        String stored = root.get("contact").get("password").asString();
        assertThat(this.secrets.isSealed(stored)).isTrue();
        assertThat(SubscriptionTicketSecrets.openPassword(this.secrets, stored)).isEqualTo("pas-un-vrai");
        assertThat(root.get("contact").get("email").asString()).isEqualTo("claire@energie.test");
        assertThat(root.get("payment_method").get("details").get("type").asString()).isEqualTo("trial");
        assertThat(details("t-scelle")).isEqualTo(untouchedSealed);
        assertThat(details("t-sans")).isEqualTo(untouchedWithout);
        assertThat(details("t-issue")).isEqualTo(untouchedIssue);

        assertThat(sealing.sealPlaintextPasswords().block()).as("second passage : rien à réécrire").isZero();
        assertThat(details("t-clair")).isEqualTo(after);
    }

    @Test
    @DisplayName("sans coffre (module coupé) : ne fait rien")
    void withoutStoreNothingHappens() {
        SubscriptionTicketPasswordSealing sealing = new SubscriptionTicketPasswordSealing(db.newDatabaseClient(),
                new StaticListableBeanFactory().getBeanProvider(TenantSecretStore.class));
        assertThat(sealing.sealPlaintextPasswords().block()).isZero();
    }

    @Test
    @DisplayName("JSON illisible : laissé tel quel, sans erreur")
    void unreadableJsonIsLeftAlone() {
        assertThat(SubscriptionTicketPasswordSealing.sealDetails(this.secrets, "{pas du json \"password\"")).isNull();
        assertThat(SubscriptionTicketPasswordSealing.sealDetails(this.secrets, null)).isNull();
    }
}
