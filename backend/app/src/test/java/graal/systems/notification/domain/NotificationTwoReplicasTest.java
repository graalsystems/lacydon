package graal.systems.notification.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.PostgresReplicaBus;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.notification.Notification;
import graal.systems.notification.jdbc.R2dbcNotificationInboxAdapterImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static graal.systems.jdbc.cluster.ReplicaTestDatabase.await;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit R3.6 : DEUX instances de {@code NotificationManager} — deux pools R2DBC, deux bus
 * {@code LISTEN}/{@code NOTIFY} — sur la MÊME base PostgreSQL, comme deux pods de {@code graal-api}.
 * Le changelog {@code s_notification} est joué tel qu'en production.
 */
class NotificationTwoReplicasTest {

    private static ReplicaTestDatabase db;
    private static Pod a;
    private static Pod b;

    /** Un « pod » : son pool, sa boîte, son bus, son manager. */
    record Pod(PostgresReplicaBus bus, NotificationManager manager) {
        static Pod start(String name) {
            PostgresReplicaBus bus = new PostgresReplicaBus(db.connections(name), db.newDatabaseClient(), Duration.ofMillis(100));
            bus.start();
            NotificationManager manager = new NotificationManager(
                    new R2dbcNotificationInboxAdapterImpl(db.newDatabaseClient(), JsonMapper.builder().build()), bus);
            bus.listening(NotificationManager.CHANNEL).block(Duration.ofSeconds(10));
            return new Pod(bus, manager);
        }

        void stop() {
            this.manager.close();
            this.bus.close();
        }
    }

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("cluster_notification");
        db.migrate("s_notification", "classpath:/db/changelog/db.changelog-notification-master.xml");
        a = Pod.start("pod-a");
        b = Pod.start("pod-b");
    }

    @AfterAll
    static void fin() {
        a.stop();
        b.stop();
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }

    private static Notification notification(String to, String subject) {
        Notification notification = new Notification();
        notification.setTo(to);
        notification.setSubject(subject);
        notification.setIcon("success");
        notification.setVars(Map.of("run", "r-1"));
        return notification;
    }

    @Test
    @DisplayName("une notification émise sur A est reçue par le websocket d'un client connecté à B")
    void sentOnAPushedToAClientOfB() throws Exception {
        List<Notification> clientDeB = new CopyOnWriteArrayList<>();
        Disposable websocket = b.manager().streamNotificationsByUser(tenant(), "claire").subscribe(clientDeB::add);

        a.manager().sendNotification(tenant(), notification("claire", "Job completed!")).block(Duration.ofSeconds(10));

        await("le client de B reçoit la notification émise sur A", Duration.ofSeconds(10), () -> !clientDeB.isEmpty());
        assertThat(clientDeB.getFirst().getSubject()).isEqualTo("Job completed!");
        assertThat(clientDeB.getFirst().getVars()).containsEntry("run", "r-1");
        websocket.dispose();
    }

    @Test
    @DisplayName("un client de B ne reçoit pas les notifications d'un autre destinataire")
    void onlyTheRecipient() throws Exception {
        List<Notification> clientDeB = new CopyOnWriteArrayList<>();
        Disposable websocket = b.manager().streamNotificationsByUser(tenant(), "bruno").subscribe(clientDeB::add);

        a.manager().sendNotification(tenant(), notification("autre", "pas pour bruno")).block(Duration.ofSeconds(10));
        a.manager().sendNotification(tenant(), notification("bruno", "pour bruno")).block(Duration.ofSeconds(10));

        await("bruno reçoit la sienne", Duration.ofSeconds(10), () -> !clientDeB.isEmpty());
        Thread.sleep(300);
        assertThat(clientDeB).extracting(Notification::getSubject).containsExactly("pour bruno");
        websocket.dispose();
    }

    @Test
    @DisplayName("la boîte est partagée : écrite par A, lue par B, bornée aux dix plus récentes")
    void inboxIsSharedAndBounded() {
        for (int i = 1; i <= 13; i++) {
            (i % 2 == 0 ? a : b).manager().sendNotification(tenant(), notification("diane", "message " + i)).block(Duration.ofSeconds(10));
        }
        List<Notification> luParB = b.manager().findNotificationsByUser(tenant(), "diane").collectList().block(Duration.ofSeconds(10));
        List<Notification> luParA = a.manager().findNotificationsByUser(tenant(), "diane").collectList().block(Duration.ofSeconds(10));

        assertThat(luParB).extracting(Notification::getSubject)
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(4, 13).mapToObj(i -> "message " + i).toList());
        assertThat(luParA).extracting(Notification::getSubject).isEqualTo(luParB.stream().map(Notification::getSubject).toList());
    }
}
