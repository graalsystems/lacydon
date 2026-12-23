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
 * The "several replicas" foundation (audit R3.6) against a REAL PostgreSQL: two
 * {@code LISTEN}/{@code NOTIFY} buses and two elections by advisory lock, each with ITS connection,
 * on the same database — two pods.
 */
class PostgresReplicaClusterTest {

    private static ReplicaTestDatabase db;
    private final List<AutoCloseable> opened = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("cluster_foundation");
    }

    @AfterEach
    void shutDown() throws Exception {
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
    @DisplayName("a message published by A is received by B — and by A itself")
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

        await("B receives A's message", Duration.ofSeconds(10), () -> onB.contains("42:claire"));
        await("A receives its own message", Duration.ofSeconds(10), () -> onA.contains("42:claire"));
        sa.dispose();
        sb.dispose();
    }

    @Test
    @DisplayName("a channel name that is not an identifier and a payload of more than 7900 bytes are refused")
    void channelAndPayloadAreBounded() {
        PostgresReplicaBus a = bus("bus-a");
        assertThatThrownBy(() -> a.publish("graal; drop table x", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> a.publish("graal_test", "x".repeat(8000)).block()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("listening cut on the server side resumes on its own, and the subscriber receives RESYNC then the following messages")
    void listenerReconnectsAndResyncs() throws Exception {
        PostgresReplicaBus a = bus("bus-a");
        PostgresReplicaBus b = bus("bus-b");
        List<String> onB = new CopyOnWriteArrayList<>();
        Disposable sb = b.listen("graal_resync").subscribe(onB::add);
        b.listening("graal_resync").block(Duration.ofSeconds(10));

        // B's listening connection killed server side, like a network cut.
        db.kill("bus-b");

        await("B se resynchronise", Duration.ofSeconds(30), () -> onB.contains(ReplicaBus.RESYNC));
        a.publish("graal_resync", "after").block(Duration.ofSeconds(10));
        await("B receives after the resume", Duration.ofSeconds(10), () -> onB.contains("after"));
        sb.dispose();
    }

    @Test
    @DisplayName("two elections on the same key: ONE leader ONLY; it resigns, the other takes over")
    void exactlyOneLeaderThenFailover() throws Exception {
        PostgresLeaderElection a = election("leader-a", 0x7465737400000001L);
        PostgresLeaderElection b = election("leader-b", 0x7465737400000001L);
        // graal.cluster.leader: one gauge per "pod", whose sum over the fleet is 1.
        io.micrometer.core.instrument.simple.SimpleMeterRegistry podA = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry podB = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        LeaderElection.bindGauge(podA, "run-watcher", a);
        LeaderElection.bindGauge(podB, "run-watcher", b);

        await("a leader is elected", Duration.ofSeconds(10), () -> a.isLeader() || b.isLeader());
        Thread.sleep(800); // four rounds: the other had time to try, and to fail
        assertThat(a.isLeader() ^ b.isLeader()).as("exactly one leader").isTrue();
        assertThat(leaderGauge(podA) + leaderGauge(podB)).as("sum of the fleet's gauges").isEqualTo(1.0);

        PostgresLeaderElection leader = a.isLeader() ? a : b;
        PostgresLeaderElection other = leader == a ? b : a;
        leader.close();
        assertThat(leader.isLeader()).isFalse();
        await("the other replica takes over", Duration.ofSeconds(10), other::isLeader);
        assertThat(leaderGauge(leader == a ? podA : podB)).isZero();
        assertThat(leaderGauge(other == a ? podA : podB)).isEqualTo(1.0);
    }

    private static double leaderGauge(io.micrometer.core.instrument.MeterRegistry registry) {
        return registry.get("graal.cluster.leader").tag("name", "run-watcher").gauge().value();
    }

    @Test
    @DisplayName("without PostgreSQL (a single replica): the leader gauge is 1")
    void alwaysLeaderGauge() {
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        LeaderElection.bindGauge(registry, "run-watcher", LeaderElection.ALWAYS);
        assertThat(leaderGauge(registry)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("the leader's connection killed on the server side: it resigns, the other wins, never two at once")
    void leaderConnectionKilled() throws Exception {
        long key = 0x7465737400000002L;
        PostgresLeaderElection a = election("leader-a", key);
        await("a leader", Duration.ofSeconds(10), a::isLeader);
        PostgresLeaderElection b = election("leader-b", key);
        Thread.sleep(600);
        assertThat(b.isLeader()).as("b attend").isFalse();

        List<Boolean> changesOfA = new CopyOnWriteArrayList<>();
        Disposable watch = a.leadership().subscribe(changesOfA::add);

        // The session that holds the advisory lock, killed server side.
        db.kill("leader-a");

        // a noticed the loss and steps down; then one OR the other takes the lock again (a can take it
        // back if its turn comes before b's) — but never both.
        await("a has resigned", Duration.ofSeconds(10), () -> changesOfA.contains(false));
        await("a leader again", Duration.ofSeconds(10), () -> a.isLeader() || b.isLeader());
        for (int i = 0; i < 20; i++) {
            assertThat(a.isLeader() && b.isLeader()).as("never two leaders at once").isFalse();
            Thread.sleep(50);
        }
        assertThat(a.isLeader() ^ b.isLeader()).as("exactly one leader").isTrue();
        watch.dispose();
    }

    @Test
    @DisplayName("two different keys: two independent leaders")
    void independentKeys() throws Exception {
        PostgresLeaderElection a = election("leader-a", 0x7465737400000003L);
        PostgresLeaderElection b = election("leader-b", 0x7465737400000004L);
        await("both are leaders of their key", Duration.ofSeconds(10), () -> a.isLeader() && b.isLeader());
    }
}
