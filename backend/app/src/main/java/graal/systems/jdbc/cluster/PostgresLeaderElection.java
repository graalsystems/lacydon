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
 * Élection de leader par verrou consultatif de SESSION PostgreSQL (audit R3.6).
 *
 * <h2>Le mécanisme</h2>
 * <p>Chaque réplique tient une connexion JDBC dédiée ({@link JdbcConnections}) et tente, tous les
 * {@code interval}, {@code pg_try_advisory_lock(clé)} : une seule session de la base l'obtient. Le
 * verrou vit autant que la session ; il tombe quand la connexion se ferme — arrêt propre
 * ({@link #close()}), mort du pod, coupure réseau détectée par le serveur. Le leader éprouve sa
 * connexion à chaque tour ({@code isValid}) : s'il l'a perdue, il se démet AVANT qu'un autre puisse
 * l'emporter, à un tour près.</p>
 *
 * <h2>La fenêtre qui reste</h2>
 * <p>Entre la coupure réseau d'un leader et le tour où il la constate, le serveur peut avoir libéré
 * le verrou et un autre l'avoir pris : deux leaders, pendant au plus {@code interval}. Ce que fait le
 * leader doit donc rester idempotent — c'est le cas du suivi des runs, dont chaque événement est
 * écrit par {@code insert … on conflict do nothing} (contrainte {@code event_3_constraint_1}) et
 * n'a d'effet (statut, usage) que s'il a été inséré.</p>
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

    /** Un tour : prendre le verrou si on ne l'a pas, éprouver la connexion si on l'a. Visible pour les tests. */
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
                throw new SQLException("connexion du verrou perdue");
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("Élection {} : {} — démission, nouvel essai dans {} s", this.name, e.getMessage(), this.interval.toSeconds());
            closeConnection();
            become(false);
        }
    }

    private void become(boolean value) {
        if (this.leader != value) {
            this.leader = value;
            log.info("Élection {} : cette réplique {} leader", this.name, value ? "DEVIENT" : "N'EST PLUS");
            this.changes.tryEmitNext(value);
        }
    }

    private void closeConnection() {
        if (this.connection != null) {
            try {
                this.connection.close();
            } catch (SQLException ignored) {
                // déjà morte : rien à rendre
            }
            this.connection = null;
        }
    }

    /** Démission : la connexion fermée, le verrou tombe et une autre réplique le prend au tour suivant. */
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
