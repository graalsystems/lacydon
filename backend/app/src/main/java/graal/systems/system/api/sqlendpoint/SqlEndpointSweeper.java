package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.SqlEndpointQueryRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;

/**
 * The LEADER replica cancels, on their engine, the statements nobody reads any more and those that have lasted too long,
 * and forgets the finished ones.
 */
@Slf4j
public class SqlEndpointSweeper implements SmartLifecycle {

    /** The row of a finished query is deleted after this long; its last page is served again for far less. */
    static final Duration REMEMBERED = Duration.ofHours(1);
    private static final Duration EVERY = Duration.ofSeconds(30);

    private final SqlEndpointSettings settings;
    private final SqlEndpointQueryRepositoryAdapter queries;
    private final SqlEndpointRelay relay;
    private final LeaderElection leadership;
    private final InstantSource clock;
    private volatile Disposable loop;

    SqlEndpointSweeper(SqlEndpointSettings settings, SqlEndpointQueryRepositoryAdapter queries, SqlEndpointRelay relay,
                       LeaderElection leadership, InstantSource clock) {
        this.settings = settings;
        this.queries = queries;
        this.relay = relay;
        this.leadership = leadership;
        this.clock = clock;
    }

    Mono<Void> sweep() {
        if (!this.leadership.isLeader()) {
            return Mono.empty();
        }
        Instant now = this.clock.instant();
        return this.queries.expire(now.minus(this.settings.idleTimeout()), now.minus(this.settings.maxDuration()), now)
                .concatMap(running -> this.relay.cancel(running).onErrorResume(e -> {
                    log.warn("SQL endpoint: query {} could not be cancelled: {}", running.queryId(), e.toString());
                    return Mono.empty();
                }))
                .thenMany(Flux.defer(() -> this.queries.purge(now.minus(REMEMBERED)).flux()))
                .then();
    }

    @Override
    public void start() {
        if (this.queries == null || !this.settings.enabled()) {
            return;
        }
        this.loop = Flux.interval(EVERY, EVERY, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep().onErrorResume(e -> {
                    log.error("SQL endpoint: sweep failed", e);
                    return Mono.empty();
                }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
