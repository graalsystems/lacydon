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
 * {@link ReplicaBus} sur {@code LISTEN}/{@code NOTIFY} PostgreSQL (audit R3.6).
 *
 * <h2>Écoute</h2>
 * <p>UNE connexion JDBC dédiée par réplique ({@link JdbcConnections}, hors pool), tenue par un fil
 * démon qui alterne : {@code LISTEN} des canaux demandés depuis le tour précédent, puis
 * {@code PGConnection.getNotifications(poll)}, qui rend la main au plus tard après {@code poll}.
 * Toutes les {@link #HEALTH_CHECK} secondes, la connexion est éprouvée ({@code isValid}) : une
 * connexion morte sans RST ne lève rien d'elle-même. Coupure ⇒ reconnexion avec attente, puis
 * {@link ReplicaBus#RESYNC} à chaque abonné.</p>
 *
 * <h2>Publication</h2>
 * <p>{@code select pg_notify(:canal, :charge)} par le client R2DBC de l'application : non bloquant,
 * et sans ouvrir de connexion par message.</p>
 *
 * <p>PostgreSQL remet un {@code NOTIFY} à toutes les sessions qui écoutent le canal, y compris
 * celles du processus émetteur : la réplique qui publie reçoit son propre message par le même
 * chemin que les autres. Un seul chemin de livraison, donc un seul à éprouver.</p>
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
        log.info("Diffusion entre répliques : LISTEN/NOTIFY PostgreSQL (attente {} ms)", this.poll.toMillis());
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
            return Mono.error(new IllegalArgumentException("charge utile trop grande pour NOTIFY : publier un identifiant"));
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
                                // Le nom a passé ReplicaBus.CHANNEL : un identifiant, pas une entrée.
                                statement.execute("LISTEN " + entry.getKey());
                            }
                            entry.getValue().ready.complete(null);
                        }
                    }
                    if (resync) {
                        log.info("Diffusion entre répliques : écoute rétablie, resynchronisation des abonnés");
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
                            throw new SQLException("connexion d'écoute perdue");
                        }
                        lastCheck = System.nanoTime();
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (!this.running) {
                    break;
                }
                lost = true;
                log.warn("Diffusion entre répliques : écoute interrompue ({}), nouvel essai dans {} s",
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
            // Un seul fil émet : pas d'émission concurrente. Sans abonné, le message est perdu —
            // c'est voulu, le canal n'est pas durable.
            channel.sink.tryEmitNext(payload == null ? "" : payload);
        }
    }
}
