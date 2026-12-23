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
 * The live log of a run: the server reads the log again <em>with the cursor</em> and only pushes
 * the new lines, instead of each browser reading the whole log again every 5 s.
 *
 * <p>Why server-side polling rather than one Kubernetes {@code follow=true} per container: no
 * long-lived connection to the apiserver (the shared fabric8 client is capped at 32 requests in flight, a
 * follow would occupy one per container for the whole run), nothing to do when pods or
 * containers appear or restart, and the same read as {@code GET …/logs}, already bounded
 * and resumed from the end of the log. Latency: {@link #ACTIVE} when the log is advancing.
 *
 * <p>Stateless on the server: the cursor is held by the client ({@code Last-Event-ID}), a resume on
 * another replica is exact.
 */
@Slf4j
final class RunLogStream {

    /** Delay between two reads when the log is advancing. */
    static final Duration ACTIVE = Duration.ofSeconds(1);
    /** Delay after {@link #QUIET_AFTER} consecutive empty reads. */
    static final Duration QUIET = Duration.ofSeconds(3);
    static final int QUIET_AFTER = 3;

    private RunLogStream() {
    }

    private record State(String cursor, String status, int idle, boolean terminalSeen, boolean done, boolean first,
                         List<LogStreamEvent> events) {
    }

    /**
     * @param read   reads the log from a cursor ({@code GET …/logs})
     * @param status current status of the run; empty: the run no longer exists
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
        // The status first: a run seen finished is read once more afterwards, end of its log included.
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
                                // Apiserver unreachable, pod being deleted…: we keep the cursor and retry.
                                log.debug("Unable to read the log live: {}", e.getMessage());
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
