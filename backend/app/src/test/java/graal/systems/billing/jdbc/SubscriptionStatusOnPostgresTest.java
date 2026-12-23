package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Subscription;
import graal.systems.core.Contact;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A subscription's status is written on creation (2026-10-26, end-to-end test of SaaS billing on
 * dev): it was not, and the monthly invoice issue (ADR 0089) reads an empty status as "active".
 */
class SubscriptionStatusOnPostgresTest {

    static ReplicaTestDatabase db;
    static R2DbcSubscriptionRepositoryAdapterImpl subscriptions;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("subscription_status");
        db.migrate("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml");
        subscriptions = new R2DbcSubscriptionRepositoryAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build());
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    static Subscription subscription(String status) {
        Contact contact = new Contact();
        contact.setEmail("billing@example.invalid");
        Subscription subscription = new Subscription();
        subscription.setId(UUID.randomUUID().toString());
        subscription.setContact(contact);
        subscription.setStatus(status);
        subscription.setCreated(Instant.parse("2026-10-26T10:00:00Z"));
        subscription.setUpdated(subscription.getCreated());
        return subscription;
    }

    @Test
    @DisplayName("the status set on creation is read back as is, an absent status stays absent")
    void theStatusIsWrittenAtCreation() {
        Tenant tenant = tenant("subscription-status");
        Subscription cancelled = subscriptions.createSubscription(tenant, subscription("cancelled")).block();
        Subscription active = subscriptions.createSubscription(tenant, subscription("active")).block();
        Subscription none = subscriptions.createSubscription(tenant, subscription(null)).block();

        assertThat(subscriptions.findSubscriptionById(tenant, cancelled.getId()).block().getStatus()).isEqualTo("cancelled");
        assertThat(subscriptions.findSubscriptionById(tenant, active.getId()).block().getStatus()).isEqualTo("active");
        assertThat(subscriptions.findSubscriptionById(tenant, none.getId()).block().getStatus()).isNull();
    }
}
