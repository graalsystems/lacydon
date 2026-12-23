package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ReplicaBus} on PostgreSQL {@code LISTEN}/{@code NOTIFY} (audit R3.6).
 *
 * <h2>Listening</h2>
 * <p>ONE dedicated JDBC connection per replica ({@link JdbcConnections}, outside the pool), held by a daemon
 * thread that alternates: {@code LISTEN} on the channels requested since the previous round, then
 * {@code PGConnection.getNotifications(poll)}, which returns at the latest after {@code poll}.
 * Every {@link #HEALTH_CHECK} seconds, the connection is tested ({@code isValid}): a
 * connection that died without an RST raises nothing by itself. Cut ⇒ reconnection with backoff, then
 * {@link ReplicaBus#RESYNC} to each subscriber.</p>
 *
 * <h2>Publishing</h2>
 * <p>{@code select pg_notify(:channel, :payload)} through the application's R2DBC client: non-blocking,
 * and without opening a connection per message.</p>
 *
 * <p>PostgreSQL delivers a {@code NOTIFY} to all the sessions listening to the channel, including
 * those of the sending process: the replica that publishes receives its own message by the same
 * path as the others. A single delivery path, hence only one to test.</p>
 */
@Slf4j
public class PostgresReplicaBus implements ReplicaBus, AutoCloseable {

    static final Duration HEALTH_CHECK = Duration.ofSeconds(10);
    private static final Duration RECONNECT_DELAY = Duration.ofSeconds(2);

    private final JdbcConnections connections;
    private final DatabaseClient databaseClient;
    private final Duration poll;
    private final Map<String, Channel> channels = new ConcurrentHashMap<>();

    private volatile boolean running;
    private Thread thread;

    private static final class Channel {
        final Sinks.Many<String> sink = Sinks.many().multicast().directBestEffort();
        final CompletableFuture<Void> ready = new CompletableFuture<>();
    }

    public PostgresReplicaBus(JdbcConnections connections, DatabaseClient databaseClient, Duration poll) {
        this.connections = connections;
        this.databaseClient = databaseClient;
        this.poll = poll.isNegative() || poll.isZero() ? Duration.ofMillis(500) : poll;
    }

    public synchronized void start() {
        if (this.running) {
            return;
        }
        this.running = true;
        this.thread = Thread.ofPlatform().daemon().name("graal-replica-bus").start(this::loop);
        log.info("Broadcast between replicas: PostgreSQL LISTEN/NOTIFY (wait {} ms)", this.poll.toMillis());
    }

    @Override
    public synchronized void close() {
        this.running = false;
        if (this.thread != null) {
            this.thread.interrupt();
            try {
                this.thread.join(this.poll.toMillis() * 4 + 2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            this.thread = null;
        }
        this.channels.values().forEach(c -> c.sink.tryEmitComplete());
    }

    private Channel channel(String name) {
        return this.channels.computeIfAbsent(ReplicaBus.checkChannel(name), n -> new Channel());
    }

    @Override
    public Mono<Void> publish(String channel, String payload) {
        ReplicaBus.checkChannel(channel);
        String value = payload == null ? "" : payload;
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            return Mono.error(new IllegalArgumentException("payload too large for NOTIFY: publish an identifier"));
        }
        return this.databaseClient.sql("select pg_notify(:channel, :payload)")
                .bind("channel", channel)
                .bind("payload", value)
                .fetch()
                .rowsUpdated()
                .then();
    }

    @Override
    public Flux<String> listen(String channel) {
        return Flux.defer(() -> {
            Channel c = channel(channel);
            return Mono.fromFuture(c.ready, true).thenMany(c.sink.asFlux());
        });
    }

    @Override
    public Mono<Void> listening(String channel) {
        return Mono.defer(() -> Mono.fromFuture(channel(channel).ready, true));
    }

    private void loop() {
        boolean lost = false;
        while (this.running) {
            try (Connection connection = this.connections.open()) {
                PGConnection pg = connection.unwrap(PGConnection.class);
                Set<String> listened = new HashSet<>();
                long lastCheck = System.nanoTime();
                boolean resync = lost;
                while (this.running) {
                    for (Map.Entry<String, Channel> entry : this.channels.entrySet()) {
                        if (listened.add(entry.getKey())) {
                            try (Statement statement = connection.createStatement()) {
                                // The name has passed ReplicaBus.CHANNEL: an identifier, not an input.
                                statement.execute("LISTEN " + entry.getKey());
                            }
                            entry.getValue().ready.complete(null);
                        }
                    }
                    if (resync) {
                        log.info("Broadcast between replicas: listening restored, resyncing subscribers");
                        listened.forEach(name -> emit(name, RESYNC));
                        resync = false;
                    }
                    PGNotification[] notifications = pg.getNotifications((int) this.poll.toMillis());
                    if (notifications != null) {
                        for (PGNotification notification : notifications) {
                            emit(notification.getName(), notification.getParameter());
                        }
                    }
                    if (System.nanoTime() - lastCheck > HEALTH_CHECK.toNanos()) {
                        if (!connection.isValid(5)) {
                            throw new SQLException("listening connection lost");
                        }
                        lastCheck = System.nanoTime();
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (!this.running) {
                    break;
                }
                lost = true;
                log.warn("Broadcast between replicas: listening interrupted ({}), retrying in {} s",
                        e.getMessage(), RECONNECT_DELAY.toSeconds());
                try {
                    Thread.sleep(RECONNECT_DELAY.toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void emit(String name, String payload) {
        Channel channel = this.channels.get(name);
        if (channel != null) {
            // A single thread emits: no concurrent emission. Without a subscriber, the message is lost —
            // this is intended, the channel is not durable.
            channel.sink.tryEmitNext(payload == null ? "" : payload);
        }
    }
}
