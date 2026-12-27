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
import graal.systems.notification.Sender;
import graal.systems.notification.jdbc.R2dbcNotificationInboxAdapterImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static graal.systems.jdbc.cluster.ReplicaTestDatabase.await;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit R3.6: TWO instances of {@code NotificationManager} — two R2DBC pools, two
 * {@code LISTEN}/{@code NOTIFY} buses — on the SAME PostgreSQL database, like two {@code graal-api} pods.
 * The {@code s_notification} changelog is played as in production.
 */
class NotificationTwoReplicasTest {

    private static ReplicaTestDatabase db;
    private static Pod a;
    private static Pod b;

    /** A "pod": its pool, its inbox, its bus, its manager. */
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
    static void end() {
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
    @DisplayName("a notification emitted on A is received by the websocket of a client connected to B")
    void sentOnAPushedToAClientOfB() throws Exception {
        List<Notification> clientDeB = new CopyOnWriteArrayList<>();
        Disposable websocket = b.manager().streamNotificationsByUser(tenant(), "claire").subscribe(clientDeB::add);

        a.manager().sendNotification(tenant(), notification("claire", "Job completed!")).block(Duration.ofSeconds(10));

        await("B's client receives the notification emitted on A", Duration.ofSeconds(10), () -> !clientDeB.isEmpty());
        assertThat(clientDeB.getFirst().getSubject()).isEqualTo("Job completed!");
        assertThat(clientDeB.getFirst().getVars()).containsEntry("run", "r-1");
        websocket.dispose();
    }

    @Test
    @DisplayName("the time of writing and the link come back from the table, pushed and read alike")
    void timeAndLinkOnBothPaths() throws Exception {
        List<Notification> pushed = new CopyOnWriteArrayList<>();
        Disposable websocket = b.manager().streamNotificationsByUser(tenant(), "elise").subscribe(pushed::add);
        Notification sent = notification("elise", "linked");
        sent.setLink("/projects/p/jobs/j/runs/r");
        sent.setCreated(Instant.parse("2000-01-01T00:00:00Z"));
        Instant before = Instant.now().minusSeconds(2);

        a.manager().sendNotification(tenant(), sent).block(Duration.ofSeconds(10));

        await("pushed", Duration.ofSeconds(10), () -> !pushed.isEmpty());
        Notification read = b.manager().findNotificationsByUser(tenant(), "elise", 20).blockLast(Duration.ofSeconds(10));
        assertThat(List.of(pushed.getFirst(), read)).allSatisfy(n -> {
            assertThat(n.getLink()).isEqualTo("/projects/p/jobs/j/runs/r");
            assertThat(n.getCreated()).isBetween(before, Instant.now().plusSeconds(2));
        });
        websocket.dispose();
    }

    @Test
    @DisplayName("one sender pushes out neither the platform's notifications nor another sender's, and is named")
    void aSenderPushesOutItsOwnOnly() {
        send("erin", "run failed", null);
        send("erin", "from carl", new Sender("client", "carl:1", "carl"));
        for (int i = 1; i <= 120; i++) {
            send("erin", "flood " + i, new Sender("user", "mallory", "mallory"));
        }

        List<Notification> kept = b.manager().findNotificationsByUser(tenant(), "erin", 100).collectList().block(Duration.ofSeconds(10));
        assertThat(kept).extracting(Notification::getSubject).containsExactlyElementsOf(java.util.stream.Stream.concat(
                java.util.stream.Stream.of("run failed", "from carl"),
                java.util.stream.IntStream.rangeClosed(111, 120).mapToObj(i -> "flood " + i)).toList());
        assertThat(kept.get(0).getSender()).isNull();
        assertThat(kept.get(1).getSender()).isEqualTo(new Sender("client", "carl:1", "carl"));
        assertThat(kept.get(2).getSender()).isEqualTo(new Sender("user", "mallory", "mallory"));
    }

    @Test
    @DisplayName("many senders together do not push out what the platform wrote, and stay bounded")
    void manySendersStayBounded() {
        send("frank", "run failed", null);
        for (int i = 0; i < 110; i++) {
            send("frank", "m" + i, new Sender("client", "c" + i / 10, "c" + i / 10));
        }
        assertThat(db.newDatabaseClient().sql("select count(*) from s_notification.notification where recipient = 'frank'")
                .map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10))).isEqualTo(101);
        assertThat(db.newDatabaseClient().sql("select count(*) from s_notification.notification where recipient = 'frank' and sender is null")
                .map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10))).isOne();
    }

    private static void send(String to, String subject, Sender sender) {
        Notification notification = notification(to, subject);
        notification.setSender(sender);
        a.manager().sendNotification(tenant(), notification).block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("a client of B does not receive the notifications of another recipient")
    void onlyTheRecipient() throws Exception {
        List<Notification> clientDeB = new CopyOnWriteArrayList<>();
        Disposable websocket = b.manager().streamNotificationsByUser(tenant(), "bruno").subscribe(clientDeB::add);

        a.manager().sendNotification(tenant(), notification("other", "not for bruno")).block(Duration.ofSeconds(10));
        a.manager().sendNotification(tenant(), notification("bruno", "for bruno")).block(Duration.ofSeconds(10));

        await("bruno receives his own", Duration.ofSeconds(10), () -> !clientDeB.isEmpty());
        Thread.sleep(300);
        assertThat(clientDeB).extracting(Notification::getSubject).containsExactly("for bruno");
        websocket.dispose();
    }

    @Test
    @DisplayName("the inbox is shared: written by A, read by B, bounded to the hundred most recent")
    void inboxIsSharedAndBounded() {
        for (int i = 1; i <= 103; i++) {
            (i % 2 == 0 ? a : b).manager().sendNotification(tenant(), notification("diane", "message " + i)).block(Duration.ofSeconds(10));
        }
        List<Notification> readByB = b.manager().findNotificationsByUser(tenant(), "diane", 100).collectList().block(Duration.ofSeconds(10));
        List<Notification> readByA = a.manager().findNotificationsByUser(tenant(), "diane", 100).collectList().block(Duration.ofSeconds(10));

        assertThat(readByB).extracting(Notification::getSubject)
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(4, 103).mapToObj(i -> "message " + i).toList());
        assertThat(readByA).extracting(Notification::getSubject).isEqualTo(readByB.stream().map(Notification::getSubject).toList());
    }
}
