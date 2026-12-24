package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;

/**
 * Leader election by PostgreSQL SESSION advisory lock (audit R3.6).
 *
 * <h2>The mechanism</h2>
 * <p>Each replica holds a dedicated JDBC connection ({@link JdbcConnections}) and attempts, every
 * {@code interval}, {@code pg_try_advisory_lock(key)}: only one session of the database obtains it. The
 * lock lives as long as the session; it drops when the connection closes — clean shutdown
 * ({@link #close()}), pod death, network cut detected by the server. The leader tests its
 * connection on each round ({@code isValid}): if it has lost it, it steps down BEFORE another can
 * win it, give or take one round.</p>
 *
 * <h2>The remaining window</h2>
 * <p>Between a leader's network cut and the round where it notices it, the server may have released
 * the lock and another taken it: two leaders, for at most {@code interval}. What the
 * leader does must therefore remain idempotent — this is the case of run monitoring, each event of which is
 * written by {@code insert … on conflict do nothing} (constraint {@code event_3_constraint_1}) and
 * only has an effect (status, usage) if it was inserted.</p>
 */
@Slf4j
public class PostgresLeaderElection implements LeaderElection, AutoCloseable {

    private final String name;
    private final long key;
    private final JdbcConnections connections;
    private final Duration interval;
    private final Sinks.Many<Boolean> changes = Sinks.many().replay().latest();

    private volatile boolean leader;
    private volatile boolean running;
    private Connection connection;
    private Thread thread;

    public PostgresLeaderElection(String name, long key, JdbcConnections connections, Duration interval) {
        this.name = name;
        this.key = key;
        this.connections = connections;
        this.interval = interval.isNegative() || interval.isZero() ? Duration.ofSeconds(5) : interval;
        this.changes.tryEmitNext(false);
    }

    public synchronized void start() {
        if (this.running) {
            return;
        }
        this.running = true;
        this.thread = Thread.ofPlatform().daemon().name("graal-leader-" + this.name).start(this::loop);
    }

    @Override
    public boolean isLeader() {
        return this.leader;
    }

    @Override
    public Flux<Boolean> leadership() {
        return this.changes.asFlux().distinctUntilChanged();
    }

    private void loop() {
        while (this.running) {
            tick();
            try {
                Thread.sleep(this.interval.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** A round: take the lock if we do not have it, test the connection if we do. Visible for tests. */
    synchronized void tick() {
        if (!this.running) {
            return;
        }
        try {
            if (this.connection == null) {
                this.connection = this.connections.open();
            }
            if (!this.leader) {
                try (PreparedStatement statement = this.connection.prepareStatement("select pg_try_advisory_lock(?)")) {
                    statement.setLong(1, this.key);
                    try (ResultSet rs = statement.executeQuery()) {
                        if (rs.next() && rs.getBoolean(1)) {
                            become(true);
                        }
                    }
                }
            } else if (!this.connection.isValid(Math.max(1, (int) this.interval.toSeconds()))) {
                throw new SQLException("lock connection lost");
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("Election {}: {} — stepping down, retrying in {} s", this.name, e.getMessage(), this.interval.toSeconds());
            closeConnection();
            become(false);
        }
    }

    private void become(boolean value) {
        if (this.leader != value) {
            this.leader = value;
            log.info("Election {}: this replica {} leader", this.name, value ? "BECOMES" : "IS NO LONGER");
            this.changes.tryEmitNext(value);
        }
    }

    private void closeConnection() {
        if (this.connection != null) {
            try {
                this.connection.close();
            } catch (SQLException ignored) {
                // already dead: nothing to give back
            }
            this.connection = null;
        }
    }

    /** Stepping down: the connection closed, the lock drops and another replica takes it on the next round. */
    @Override
    public void close() {
        Thread current;
        synchronized (this) {
            this.running = false;
            current = this.thread;
            this.thread = null;
            closeConnection();
            become(false);
        }
        if (current != null) {
            current.interrupt();
        }
    }
}
