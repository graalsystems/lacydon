// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.LogStreamEvent;
import graal.systems.system.PagedLogs;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Le journal d'un run en direct : le serveur relit le journal <em>avec le curseur</em> et ne pousse
 * que les lignes nouvelles, au lieu que chaque navigateur relise tout le journal toutes les 5 s.
 *
 * <p>Pourquoi un relevé côté serveur plutôt qu'un {@code follow=true} Kubernetes par conteneur : pas
 * de connexion longue vers l'apiserver (le client fabric8 partagé plafonne à 32 requêtes en vol, un
 * suivi en occuperait une par conteneur pendant tout le run), rien à faire quand des pods ou des
 * conteneurs apparaissent ou redémarrent, et la même lecture que {@code GET …/logs}, déjà bornée
 * et reprise par la fin du journal. Latence : {@link #ACTIVE} quand le journal avance.
 *
 * <p>Sans état côté serveur : le curseur est chez le client ({@code Last-Event-ID}), une reprise sur
 * une autre réplique est exacte.
 */
@Slf4j
final class RunLogStream {

    /** Délai entre deux lectures quand le journal avance. */
    static final Duration ACTIVE = Duration.ofSeconds(1);
    /** Délai après {@link #QUIET_AFTER} lectures vides de suite. */
    static final Duration QUIET = Duration.ofSeconds(3);
    static final int QUIET_AFTER = 3;

    private RunLogStream() {
    }

    private record State(String cursor, String status, int idle, boolean terminalSeen, boolean done, boolean first,
                         List<LogStreamEvent> events) {
    }

    /**
     * @param read   lecture du journal depuis un curseur ({@code GET …/logs})
     * @param status statut courant du run ; vide : le run n'existe plus
     */
    static Flux<LogStreamEvent> of(String cursor, Function<String, Mono<PagedLogs>> read, Supplier<Mono<String>> status,
                                   Set<String> terminal) {
        State seed = new State(cursor, null, 0, false, false, true, List.of());
        return Mono.just(seed)
                .expand(s -> s.done() ? Mono.empty()
                        : step(s, read, status, terminal).delaySubscription(s.first() ? Duration.ZERO : s.idle() >= QUIET_AFTER ? QUIET : ACTIVE))
                .concatMapIterable(State::events);
    }

    private static Mono<State> step(State s, Function<String, Mono<PagedLogs>> read, Supplier<Mono<String>> status, Set<String> terminal) {
        // Le statut d'abord : un run vu terminé est relu une fois de plus après coup, sa fin de journal comprise.
        return status.get()
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(current -> {
                    if (current.isEmpty()) {
                        return Mono.just(new State(s.cursor(), s.status(), s.idle(), true, true, false,
                                List.of(LogStreamEvent.end(Objects.requireNonNullElse(s.status(), "deleted")))));
                    }
                    String now = current.get();
                    boolean isTerminal = terminal.contains(now.toLowerCase());
                    return read.apply(s.cursor())
                            .onErrorResume(e -> {
                                // Apiserver injoignable, pod en cours de suppression… : on garde le curseur et on réessaie.
                                log.debug("Lecture du journal en direct impossible : {}", e.getMessage());
                                return Mono.empty();
                            })
                            .map(java.util.Optional::of)
                            .defaultIfEmpty(java.util.Optional.empty())
                            .map(page -> {
                                List<LogStreamEvent> events = new ArrayList<>();
                                if (!now.equals(s.status())) {
                                    events.add(LogStreamEvent.status(now, isTerminal));
                                }
                                String next = s.cursor();
                                boolean lines = page.isPresent() && page.get().getLogs() != null && !page.get().getLogs().isEmpty();
                                if (lines) {
                                    next = page.get().getCursor();
                                    events.add(LogStreamEvent.log(next, page.get().getLogs()));
                                }
                                boolean done = isTerminal && s.terminalSeen() && !lines;
                                if (done) {
                                    events.add(LogStreamEvent.end(now));
                                }
                                return new State(next, now, lines ? 0 : s.idle() + 1, isTerminal, done, false, events);
                            });
                });
    }
}
