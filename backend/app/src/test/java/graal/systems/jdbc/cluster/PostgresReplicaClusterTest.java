package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static graal.systems.jdbc.cluster.ReplicaTestDatabase.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le socle « plusieurs répliques » (audit R3.6) contre un VRAI PostgreSQL : deux bus
 * {@code LISTEN}/{@code NOTIFY} et deux élections par verrou consultatif, chacun avec SA connexion,
 * sur la même base — deux pods.
 */
class PostgresReplicaClusterTest {

    private static ReplicaTestDatabase db;
    private final List<AutoCloseable> opened = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("cluster_socle");
    }

    @AfterEach
    void fermer() throws Exception {
        for (AutoCloseable c : this.opened) {
            c.close();
        }
        this.opened.clear();
    }

    private PostgresReplicaBus bus(String pod) {
        PostgresReplicaBus bus = new PostgresReplicaBus(db.connections(pod), db.newDatabaseClient(), Duration.ofMillis(100));
        bus.start();
        this.opened.add(bus);
        return bus;
    }

    private PostgresLeaderElection election(String pod, long key) {
        PostgresLeaderElection election = new PostgresLeaderElection("test", key, db.connections(pod), Duration.ofMillis(200));
        election.start();
        this.opened.add(election);
        return election;
    }

    @Test
    @DisplayName("un message publié par A est reçu par B — et par A lui-même")
    void publishedOnAReceivedOnB() throws Exception {
        PostgresReplicaBus a = bus("bus-a");
        PostgresReplicaBus b = bus("bus-b");
        List<String> onA = new CopyOnWriteArrayList<>();
        List<String> onB = new CopyOnWriteArrayList<>();
        Disposable sa = a.listen("graal_test").subscribe(onA::add);
        Disposable sb = b.listen("graal_test").subscribe(onB::add);
        a.listening("graal_test").block(Duration.ofSeconds(10));
        b.listening("graal_test").block(Duration.ofSeconds(10));

        a.publish("graal_test", "42:claire").block(Duration.ofSeconds(10));

        await("B reçoit le message de A", Duration.ofSeconds(10), () -> onB.contains("42:claire"));
        await("A reçoit son propre message", Duration.ofSeconds(10), () -> onA.contains("42:claire"));
        sa.dispose();
        sb.dispose();
    }

    @Test
    @DisplayName("un nom de canal hors identifiant et une charge utile de plus de 7900 octets sont refusés")
    void channelAndPayloadAreBounded() {
        PostgresReplicaBus a = bus("bus-a");
        assertThatThrownBy(() -> a.publish("graal; drop table x", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> a.publish("graal_test", "x".repeat(8000)).block()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("l'écoute coupée côté serveur reprend seule, et l'abonné reçoit RESYNC puis les messages suivants")
    void listenerReconnectsAndResyncs() throws Exception {
        PostgresReplicaBus a = bus("bus-a");
        PostgresReplicaBus b = bus("bus-b");
        List<String> onB = new CopyOnWriteArrayList<>();
        Disposable sb = b.listen("graal_resync").subscribe(onB::add);
        b.listening("graal_resync").block(Duration.ofSeconds(10));

        // La connexion d'écoute de B tuée côté serveur, comme une coupure réseau.
        db.kill("bus-b");

        await("B se resynchronise", Duration.ofSeconds(30), () -> onB.contains(ReplicaBus.RESYNC));
        a.publish("graal_resync", "apres").block(Duration.ofSeconds(10));
        await("B reçoit après la reprise", Duration.ofSeconds(10), () -> onB.contains("apres"));
        sb.dispose();
    }

    @Test
    @DisplayName("deux élections sur la même clé : UN SEUL leader ; il démissionne, l'autre prend la main")
    void exactlyOneLeaderThenFailover() throws Exception {
        PostgresLeaderElection a = election("leader-a", 0x7465737400000001L);
        PostgresLeaderElection b = election("leader-b", 0x7465737400000001L);
        // graal.cluster.leader : une jauge par « pod », dont la somme sur la flotte vaut 1.
        io.micrometer.core.instrument.simple.SimpleMeterRegistry podA = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry podB = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        LeaderElection.bindGauge(podA, "run-watcher", a);
        LeaderElection.bindGauge(podB, "run-watcher", b);

        await("un leader est élu", Duration.ofSeconds(10), () -> a.isLeader() || b.isLeader());
        Thread.sleep(800); // quatre tours : l'autre a eu le temps d'essayer, et d'échouer
        assertThat(a.isLeader() ^ b.isLeader()).as("exactement un leader").isTrue();
        assertThat(leaderGauge(podA) + leaderGauge(podB)).as("somme des jauges de la flotte").isEqualTo(1.0);

        PostgresLeaderElection leader = a.isLeader() ? a : b;
        PostgresLeaderElection other = leader == a ? b : a;
        leader.close();
        assertThat(leader.isLeader()).isFalse();
        await("l'autre réplique prend la main", Duration.ofSeconds(10), other::isLeader);
        assertThat(leaderGauge(leader == a ? podA : podB)).isZero();
        assertThat(leaderGauge(other == a ? podA : podB)).isEqualTo(1.0);
    }

    private static double leaderGauge(io.micrometer.core.instrument.MeterRegistry registry) {
        return registry.get("graal.cluster.leader").tag("name", "run-watcher").gauge().value();
    }

    @Test
    @DisplayName("sans PostgreSQL (une seule réplique) : la jauge du leader vaut 1")
    void alwaysLeaderGauge() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        LeaderElection.bindGauge(registry, "run-watcher", LeaderElection.ALWAYS);
        assertThat(leaderGauge(registry)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("la connexion du leader tuée côté serveur : il démissionne, l'autre l'emporte, jamais deux à la fois")
    void leaderConnectionKilled() throws Exception {
        long key = 0x7465737400000002L;
        PostgresLeaderElection a = election("leader-a", key);
        await("a leader", Duration.ofSeconds(10), a::isLeader);
        PostgresLeaderElection b = election("leader-b", key);
        Thread.sleep(600);
        assertThat(b.isLeader()).as("b attend").isFalse();

        List<Boolean> changesOfA = new CopyOnWriteArrayList<>();
        Disposable watch = a.leadership().subscribe(changesOfA::add);

        // La session qui tient le verrou consultatif, tuée côté serveur.
        db.kill("leader-a");

        // a constate la perte et démissionne ; ensuite l'un OU l'autre reprend le verrou (a peut le
        // reprendre si son tour vient avant celui de b) — mais jamais les deux.
        await("a démissionne", Duration.ofSeconds(10), () -> changesOfA.contains(false));
        await("un leader de nouveau", Duration.ofSeconds(10), () -> a.isLeader() || b.isLeader());
        for (int i = 0; i < 20; i++) {
            assertThat(a.isLeader() && b.isLeader()).as("jamais deux leaders à la fois").isFalse();
            Thread.sleep(50);
        }
        assertThat(a.isLeader() ^ b.isLeader()).as("exactement un leader").isTrue();
        watch.dispose();
    }

    @Test
    @DisplayName("deux clés différentes : deux leaders indépendants")
    void independentKeys() throws Exception {
        PostgresLeaderElection a = election("leader-a", 0x7465737400000003L);
        PostgresLeaderElection b = election("leader-b", 0x7465737400000004L);
        await("les deux sont leaders de leur clé", Duration.ofSeconds(10), () -> a.isLeader() && b.isLeader());
    }
}
