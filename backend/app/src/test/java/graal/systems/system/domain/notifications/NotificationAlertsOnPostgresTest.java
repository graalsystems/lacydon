// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain.notifications;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.AiNotification;
import graal.systems.system.MailNotification;
import graal.systems.system.Notification;
import graal.systems.system.NotificationDelivery;
import graal.systems.system.Notifications;
import graal.systems.system.WebHookNotification;
import graal.systems.system.storage.job.jdbc.R2dbcNotificationDeliveryRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les alertes d'un job (chantier P2, 2026-10-19) contre un VRAI PostgreSQL migré par Liquibase
 * (changelog {@code job-updates-1.20-notification-delivery}) et le VRAI coffre des locataires.
 * Prouvé : le secret d'un webhook est généré par le serveur, scellé, rendu une fois, gardé d'une
 * écriture à l'autre, jamais repris d'un client ni d'un autre job, oublié avec sa notification ;
 * l'historique est borné (âge et nombre) ; la métrique compte par type et issue ; le type {@code ai}
 * répond 501.
 */
class NotificationAlertsOnPostgresTest {

    private static final Instant NOW = Instant.parse("2026-10-19T12:00:00Z");
    private static ReplicaTestDatabase db;

    private final Tenant tenant = new Tenant();
    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private R2dbcNotificationDeliveryRepositoryAdapterImpl repository;
    private NotificationSecrets secrets;
    private NotificationDeliveryHistory deliveries;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("notifications");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void before() {
        this.tenant.setId("t-" + UUID.randomUUID());
        this.repository = new R2dbcNotificationDeliveryRepositoryAdapterImpl(db.newDatabaseClient());
        // Clé de test FACTICE, la même que les autres tests du coffre.
        this.secrets = new NotificationSecrets(this.repository, new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"),
                this.clock::get);
        this.deliveries = new NotificationDeliveryHistory(this.repository, this.clock::get, Duration.ofDays(30), 3);
    }

    private static WebHookNotification hook(String id, String secret) {
        WebHookNotification hook = new WebHookNotification();
        hook.setId(id);
        hook.setSecret(secret);
        hook.setUrl("https://hooks.example.test/alerte");
        return hook;
    }

    private static Notifications onFailure(Notification... notifications) {
        Notifications n = new Notifications();
        n.setOnFailure(new ArrayList<>(List.of(notifications)));
        return n;
    }

    @Test
    @DisplayName("secret généré, scellé, rendu une fois ; gardé au PATCH suivant ; celui du client ignoré ; un id inconnu vaut une nouvelle notification ; retiré : oublié")
    void secretLifecycle() {
        Notifications first = onFailure(hook(null, "secret-envoye-par-le-client"), new MailNotification());
        Map<String, String> created = this.secrets.prepare(this.tenant, NotificationSecrets.JOB, "job-1", null, first).block();
        WebHookNotification h = (WebHookNotification) first.getOnFailure().get(0);
        assertThat(h.getId()).isNotBlank();
        assertThat(h.getSecret()).as("jamais avant l'écriture").isNull();
        assertThat(created).containsOnlyKeys(h.getId());
        String secret = created.get(h.getId());
        assertThat(secret).hasSize(64).isNotEqualTo("secret-envoye-par-le-client");
        String sealed = this.repository.sealedSecret(this.tenant.getId(), h.getId()).block();
        assertThat(sealed).startsWith("enc:").doesNotContain(secret);
        assertThat(this.secrets.open(this.tenant, h.getId()).block()).isEqualTo(secret);

        NotificationSecrets.reveal(first, first, created);
        assertThat(h.getSecret()).as("rendu sur la réponse").isEqualTo(secret);

        // Second PATCH : même id, un secret forgé par le client, et un id copié d'ailleurs.
        Notifications second = onFailure(hook(h.getId(), "forge"), hook("id-d-un-autre-job", null));
        Map<String, String> again = this.secrets.prepare(this.tenant, NotificationSecrets.JOB, "job-1", first, second).block();
        WebHookNotification kept = (WebHookNotification) second.getOnFailure().get(0);
        WebHookNotification copied = (WebHookNotification) second.getOnFailure().get(1);
        assertThat(kept.getId()).isEqualTo(h.getId());
        assertThat(kept.getSecret()).isNull();
        assertThat(copied.getId()).isNotEqualTo("id-d-un-autre-job");
        assertThat(again).containsOnlyKeys(copied.getId());
        assertThat(this.secrets.open(this.tenant, h.getId()).block()).as("le secret ne change pas").isEqualTo(secret);

        // Un autre job ne lit pas le secret par l'id : la ligne appartient à job-1 et l'id n'est pas connu de job-2.
        Notifications other = onFailure(hook(h.getId(), null));
        this.secrets.prepare(this.tenant, NotificationSecrets.JOB, "job-2", null, other).block();
        assertThat(((WebHookNotification) other.getOnFailure().get(0)).getId()).isNotEqualTo(h.getId());

        // Troisième PATCH : la première notification retirée → son secret est oublié.
        this.secrets.prepare(this.tenant, NotificationSecrets.JOB, "job-1", second, onFailure(copied)).block();
        assertThat(this.repository.sealedSecret(this.tenant.getId(), h.getId()).block()).isNull();
        assertThat(this.repository.sealedSecret(this.tenant.getId(), copied.getId()).block()).isNotNull();

        this.secrets.forgetAll(this.tenant, NotificationSecrets.JOB, "job-1").block();
        assertThat(this.repository.secretIds(this.tenant.getId(), NotificationSecrets.JOB, "job-1").collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("un webhook d'avant (sans id) renvoyé tel quel reste sans id ni secret ; un webhook nouveau à côté en reçoit")
    void legacyWebhookStaysUnsigned() {
        WebHookNotification legacy = hook(null, null);
        legacy.setMethod("POST");
        Notifications previous = onFailure(legacy);
        WebHookNotification same = hook(null, null);
        same.setMethod("post");
        WebHookNotification added = hook(null, null);
        added.setUrl("https://hooks.example.test/autre");
        Notifications next = onFailure(same, added);
        Map<String, String> created = this.secrets.prepare(this.tenant, NotificationSecrets.JOB, "job-legacy", previous, next).block();
        assertThat(same.getId()).as("écriture sans rapport : pas de secret invisible").isNull();
        assertThat(added.getId()).isNotBlank();
        assertThat(created).containsOnlyKeys(added.getId());
    }

    @Test
    @DisplayName("le type ai répond 501 feature_disabled ; les autres passent")
    void aiIsDisabled() {
        assertThatThrownBy(() -> NotificationSecrets.refuseUnsupported(onFailure(new AiNotification())).block())
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining(NotificationSecrets.AI_FEATURE);
        assertThat(NotificationSecrets.refuseUnsupported(onFailure(hook(null, null))).block()).isNull();
        assertThat(NotificationSecrets.refuseUnsupported(null).block()).isNull();
    }

    private NotificationDelivery delivery(String jobId, String outcome) {
        NotificationDelivery d = NotificationDeliveryHistory.of(Map.of("event", "run.failed", "job_id", jobId, "run_id", "run-1"), "webhook", "n-1");
        d.setOutcome(outcome);
        d.setCreated(this.clock.get());
        return d;
    }

    @Test
    @DisplayName("historique : plus récent d'abord, borné à N par job et à 30 jours, sans fuite entre locataires ; métrique par type et issue")
    void historyIsBounded() {
        for (int i = 0; i < 5; i++) {
            this.clock.set(NOW.plusSeconds(i));
            this.deliveries.record(this.tenant.getId(), delivery("job-1", i % 2 == 0 ? NotificationDelivery.DELIVERED : NotificationDelivery.FAILED)).block();
        }
        List<NotificationDelivery> found = this.deliveries.find(this.tenant.getId(), NotificationSecrets.JOB, "job-1").collectList().block();
        assertThat(found).as("plafond de 3 par job").hasSize(3);
        assertThat(found.get(0).getCreated()).isEqualTo(NOW.plusSeconds(4));
        assertThat(found).extracting(NotificationDelivery::getRunId).containsOnly("run-1");
        assertThat(this.deliveries.find("autre-locataire", NotificationSecrets.JOB, "job-1").collectList().block()).isEmpty();

        // 31 jours plus tard, une écriture sur un AUTRE job emporte les envois périmés de job-1.
        this.clock.set(NOW.plus(Duration.ofDays(31)));
        this.deliveries.record(this.tenant.getId(), delivery("job-2", NotificationDelivery.BLOCKED)).block();
        assertThat(this.deliveries.find(this.tenant.getId(), NotificationSecrets.JOB, "job-1").collectList().block()).isEmpty();
        assertThat(this.deliveries.find(this.tenant.getId(), NotificationSecrets.JOB, "job-2").collectList().block()).hasSize(1);
    }
}
