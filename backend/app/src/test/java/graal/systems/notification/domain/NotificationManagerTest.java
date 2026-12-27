// SPDX-License-Identifier: Apache-2.0
package graal.systems.notification.domain;

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.notification.Notification;
import graal.systems.notification.adapter.NotificationInboxAdapter;
import graal.systems.notification.port.NotificationManagerInputPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The notification inbox keeps the most RECENT ones. It kept the oldest and silently discarded the
 * new one beyond ten — measured in workstream 13 (docs/handoff/J3-13.md §2): the "Agent" badge
 * of act 7a did not light up if the inbox was full.
 *
 * <p>Here, an in-memory inbox that follows the table's rule; the table itself, with two
 * replicas, is exercised by {@code NotificationTwoReplicasTest}.</p>
 */
class NotificationManagerTest {

    /** The rule of {@code R2dbcNotificationInboxAdapterImpl}, in memory. */
    static final class MemoryInbox implements NotificationInboxAdapter {
        record Row(long seq, Notification notification) {
        }

        final List<Row> rows = new CopyOnWriteArrayList<>();
        final AtomicLong seq = new AtomicLong();

        @Override
        public Mono<Long> append(String tenantId, Notification notification, int keep, int perSender) {
            long id = this.seq.incrementAndGet();
            this.rows.add(new Row(id, notification));
            List<Row> mine = this.rows.stream().filter(r -> r.notification().getTo().equals(notification.getTo())).toList();
            mine.subList(0, Math.max(0, mine.size() - keep)).forEach(this.rows::remove);
            return Mono.just(id);
        }

        @Override
        public Flux<Notification> latest(String recipient, int limit) {
            List<Notification> mine = new ArrayList<>(this.rows.stream().filter(r -> r.notification().getTo().equals(recipient))
                    .map(Row::notification).toList());
            return Flux.fromIterable(mine.subList(Math.max(0, mine.size() - limit), mine.size()));
        }

        @Override
        public Mono<Notification> find(long seq) {
            return Mono.justOrEmpty(this.rows.stream().filter(r -> r.seq() == seq).map(Row::notification).findFirst());
        }
    }

    private static Notification notification(String recipientName, String title) {
        Notification notification = new Notification();
        notification.setTo(recipientName);
        notification.setSubject(title);
        return notification;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }

    @Test
    void beyond_the_cap_the_oldest_ones_go() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();
        String claire = "claire";

        int cap = NotificationManagerInputPort.INBOX_DEPTH;
        for (int i = 1; i <= cap + 3; i++) {
            manager.sendNotification(tenant, notification(claire, "message " + i)).block();
        }

        List<Notification> mailbox = manager.findNotificationsByUser(tenant, claire, cap).collectList().block();
        assertThat(mailbox).hasSize(cap);
        assertThat(mailbox.stream().map(Notification::getSubject))
                .as("the most recent are kept, the last one sent is present")
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(4, cap + 3)
                        .mapToObj(i -> "message " + i).toList());
    }

    @Test
    void below_the_cap_nothing_is_dropped() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();

        manager.sendNotification(tenant, notification("claire", "une")).block();
        manager.sendNotification(tenant, notification("claire", "two")).block();

        assertThat(manager.findNotificationsByUser(tenant, "claire", NotificationManagerInputPort.DEFAULT_SIZE).collectList().block())
                .extracting(Notification::getSubject).containsExactly("une", "two");
    }

    private static Notification sent(String link) {
        MemoryInbox inbox = new MemoryInbox();
        NotificationManager manager = new NotificationManager(inbox, new LocalReplicaBus());
        Notification notification = notification("claire", "linked");
        notification.setLink(link);
        manager.sendNotification(tenant(), notification).block();
        assertThat(inbox.rows).as("sent whatever its link").hasSize(1);
        return inbox.rows.getFirst().notification();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/jobs/j/runs/r", "/projects/p/jobs/j/runs/r?tab=logs#end", "/notifications"})
    void a_path_of_the_console_is_kept(String link) {
        assertThat(sent(link).getLink()).isEqualTo(link);
    }

    @ParameterizedTest
    @ValueSource(strings = {"//evil.example", "/\\evil", "javascript:alert(1)", "https://evil.example/x", "jobs/j", "",
            "/jobs\n/x", "/\t/evil.example", "/..", "/jobs/../../other", "/%2E%2e/other", "/./jobs"})
    void a_link_that_could_leave_the_console_is_dropped(String link) {
        assertThat(sent(link).getLink()).isNull();
    }

    @Test
    void a_link_is_at_most_500_characters() {
        assertThat(sent("/" + "a".repeat(499)).getLink()).hasSize(500);
        assertThat(sent("/" + "a".repeat(500)).getLink()).isNull();
    }

    @Test
    void the_stream_pushes_only_to_its_recipient_and_is_released_on_close() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();
        List<String> received = new CopyOnWriteArrayList<>();
        Disposable websocket = manager.streamNotificationsByUser(tenant, "claire").subscribe(n -> received.add(n.getSubject()));

        manager.sendNotification(tenant, notification("claire", "for claire")).block();
        manager.sendNotification(tenant, notification("bruno", "for bruno")).block();

        assertThat(received).containsExactly("for claire");
        assertThat(manager.localRecipients()).isEqualTo(1);
        websocket.dispose();
        assertThat(manager.localRecipients()).as("the last closed websocket frees the entry").isZero();
    }

    @Test
    void a_notification_without_recipient_is_ignored() {
        MemoryInbox inbox = new MemoryInbox();
        NotificationManager manager = new NotificationManager(inbox, new LocalReplicaBus());
        manager.sendNotification(tenant(), notification(null, "orphan")).block();
        assertThat(inbox.rows).isEmpty();
    }
}
