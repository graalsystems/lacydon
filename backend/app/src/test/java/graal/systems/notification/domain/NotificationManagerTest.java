// SPDX-License-Identifier: Apache-2.0
package graal.systems.notification.domain;

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.notification.Notification;
import graal.systems.notification.adapter.NotificationInboxAdapter;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La boite de notifications garde les plus RECENTES. Elle gardait les plus anciennes et jetait la
 * nouvelle en silence au-dela de dix — mesure du chantier 13 (docs/handoff/J3-13.md §2) : le badge
 * « Agent » de l'acte 7a ne s'allumait pas si la boite etait pleine.
 *
 * <p>Ici, une boite en memoire qui suit la regle de la table ; la table elle-meme, a deux
 * repliques, est eprouvee par {@code NotificationTwoReplicasTest}.</p>
 */
class NotificationManagerTest {

    /** La regle de {@code R2dbcNotificationInboxAdapterImpl}, en memoire. */
    static final class MemoryInbox implements NotificationInboxAdapter {
        record Row(long seq, Notification notification) {
        }

        final List<Row> rows = new CopyOnWriteArrayList<>();
        final AtomicLong seq = new AtomicLong();

        @Override
        public Mono<Long> append(String tenantId, Notification notification, int keep) {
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

    private static Notification notification(String destinataire, String titre) {
        Notification notification = new Notification();
        notification.setTo(destinataire);
        notification.setSubject(titre);
        return notification;
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return tenant;
    }

    @Test
    void au_dela_du_plafond_ce_sont_les_plus_anciennes_qui_partent() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();
        String claire = "claire";

        int plafond = NotificationManager.MAX_NOTIFICATIONS_PAR_UTILISATEUR;
        for (int i = 1; i <= plafond + 3; i++) {
            manager.sendNotification(tenant, notification(claire, "message " + i)).block();
        }

        List<Notification> boite = manager.findNotificationsByUser(tenant, claire).collectList().block();
        assertThat(boite).hasSize(plafond);
        assertThat(boite.stream().map(Notification::getSubject))
                .as("les plus recentes sont gardees, la derniere envoyee est presente")
                .containsExactlyElementsOf(java.util.stream.IntStream.rangeClosed(4, plafond + 3)
                        .mapToObj(i -> "message " + i).toList());
    }

    @Test
    void sous_le_plafond_rien_n_est_jete() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();

        manager.sendNotification(tenant, notification("claire", "une")).block();
        manager.sendNotification(tenant, notification("claire", "deux")).block();

        assertThat(manager.findNotificationsByUser(tenant, "claire").collectList().block())
                .extracting(Notification::getSubject).containsExactly("une", "deux");
    }

    @Test
    void le_flux_ne_pousse_qu_a_son_destinataire_et_se_libere_a_la_fermeture() {
        NotificationManager manager = new NotificationManager(new MemoryInbox(), new LocalReplicaBus());
        Tenant tenant = tenant();
        List<String> recus = new CopyOnWriteArrayList<>();
        Disposable websocket = manager.streamNotificationsByUser(tenant, "claire").subscribe(n -> recus.add(n.getSubject()));

        manager.sendNotification(tenant, notification("claire", "pour claire")).block();
        manager.sendNotification(tenant, notification("bruno", "pour bruno")).block();

        assertThat(recus).containsExactly("pour claire");
        assertThat(manager.localRecipients()).isEqualTo(1);
        websocket.dispose();
        assertThat(manager.localRecipients()).as("le dernier websocket ferme libere l'entree").isZero();
    }

    @Test
    void une_notification_sans_destinataire_est_ignoree() {
        MemoryInbox inbox = new MemoryInbox();
        NotificationManager manager = new NotificationManager(inbox, new LocalReplicaBus());
        manager.sendNotification(tenant(), notification(null, "orpheline")).block();
        assertThat(inbox.rows).isEmpty();
    }
}
