// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.jdbc;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.billing.Subscription;
import graal.systems.billing.jdbc.R2DbcSubscriptionRepositoryAdapterImpl;
import graal.systems.core.Contact;
import graal.systems.core.Group;
import graal.systems.core.Tenant;
import graal.systems.iam.jdbc.R2DbcLocalGroupRepositoryAdapterImpl;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deux mises à jour qui échouaient sur ce qu'elles liaient (relevées avec la dette 29, 2026-10-06),
 * contre un vrai PostgreSQL migré par Liquibase.
 */
class UpdateBindingsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("update_bindings");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static String one(String sql) throws Exception {
        try (Connection connection = db.connections().open(); Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    @DisplayName("abonnement : la mise à jour écrit le JSON du contact (avant : l'objet Contact lié tel quel, aucun codec, échec)")
    void subscriptionContactIsWrittenAsJson() throws Exception {
        R2DbcSubscriptionRepositoryAdapterImpl subscriptions = new R2DbcSubscriptionRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant tenant = tenant("t-sub");
        Subscription subscription = new Subscription();
        subscription.setId(UUID.randomUUID().toString());
        subscription.setStatus("active");
        Contact before = new Contact();
        before.setEmail("avant@exemple.test");
        subscription.setContact(before);
        subscription.setCreated(now());
        subscription.setUpdated(now());
        subscriptions.createSubscription(tenant, subscription).block();

        Contact after = new Contact();
        after.setEmail("apres@exemple.test");
        subscription.setContact(after);
        subscription.setUpdated(now());
        subscriptions.updateSubscription(tenant, subscription).block();

        assertThat(one("select contact from s_billing.subscription where id = '" + subscription.getId() + "'"))
                .contains("apres@exemple.test").doesNotContain("avant@exemple.test");
    }

    @Test
    @DisplayName("groupe : une mise à jour sans description écrit NULL (avant : bind(…, null), « must not be null », 400 par le filet)")
    void groupWithoutDescriptionIsUpdated() throws Exception {
        R2DbcLocalGroupRepositoryAdapterImpl groups = new R2DbcLocalGroupRepositoryAdapterImpl(db.newDatabaseClient(), JSON);
        Tenant tenant = tenant("t-grp");
        Group group = new Group();
        group.setId(UUID.randomUUID().toString());
        group.setName("Analystes");
        group.setDescription("avant");
        group.setCreated(now());
        group.setUpdated(now());
        groups.createGroup(tenant, group).block();

        group.setName("Analystes renommés");
        group.setDescription(null);
        group.setUpdated(now());
        groups.updateGroup(tenant, group).block();

        assertThat(one("select name from s_iam.\"group\" where id = '" + group.getId() + "'")).isEqualTo("Analystes renommés");
        assertThat(one("select description from s_iam.\"group\" where id = '" + group.getId() + "'")).isNull();
    }
}
