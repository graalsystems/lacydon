package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link ReplicaBus} en mémoire, local au processus : correct pour UNE réplique, et pour les tests.
 * Retenu quand la base n'est pas PostgreSQL (aucun {@code LISTEN}/{@code NOTIFY}).
 */
public class LocalReplicaBus implements ReplicaBus {

    private final Map<String, Sinks.Many<String>> sinks = new ConcurrentHashMap<>();

    private Sinks.Many<String> sink(String channel) {
        return this.sinks.computeIfAbsent(ReplicaBus.checkChannel(channel), c -> Sinks.many().multicast().directBestEffort());
    }

    @Override
    public Mono<Void> publish(String channel, String payload) {
        return Mono.fromRunnable(() -> {
            Sinks.Many<String> sink = sink(channel);
            synchronized (sink) {
                sink.tryEmitNext(payload);
            }
        });
    }

    @Override
    public Flux<String> listen(String channel) {
        return Flux.defer(() -> sink(channel).asFlux());
    }

    @Override
    public Mono<Void> listening(String channel) {
        ReplicaBus.checkChannel(channel);
        return Mono.empty();
    }
}
