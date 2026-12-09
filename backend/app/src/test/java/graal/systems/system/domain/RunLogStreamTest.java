// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.LogEntry;
import graal.systems.system.LogLines;
import graal.systems.system.LogStreamEvent;
import graal.systems.system.PagedLogs;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import static org.assertj.core.api.Assertions.assertThat;

class RunLogStreamTest {

    private static final Set<String> TERMINAL = JobManager.TERMINAL;

    /** Un run scénarisé : à chaque lecture, le statut et les lignes du tour suivant. */
    private static final class Script {
        final Deque<String> statuses = new ArrayDeque<>();
        final Deque<List<String>> pages = new ArrayDeque<>();
        final List<String> cursorsAsked = new ArrayList<>();
        int page;

        Mono<String> status() {
            return statuses.size() > 1 ? Mono.just(statuses.poll()) : Mono.justOrEmpty(statuses.peek());
        }

        Mono<PagedLogs> read(String cursor) {
            cursorsAsked.add(cursor);
            List<String> lines = pages.isEmpty() ? List.of() : pages.poll();
            PagedLogs logs = new PagedLogs();
            logs.setLogs(lines.stream().map(m -> LogLines.entry(Instant.EPOCH, "driver", m, "info")).toList());
            logs.setCursor(lines.isEmpty() ? cursor : "c" + (++page));
            return Mono.just(logs);
        }
    }

    @Test
    @DisplayName("les lignes nouvelles seulement, le curseur suivi, le statut au changement, puis end après la fin du journal")
    void followsUntilTheEnd() {
        Script run = new Script();
        run.statuses.addAll(List.of("running", "running", "complete"));
        run.pages.addAll(List.of(List.of("a", "b"), List.of(), List.of("c"), List.of()));

        List<LogStreamEvent> events = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> RunLogStream.of(null, run::read, run::status, TERMINAL))
                .thenAwait(Duration.ofMinutes(1))
                .recordWith(() -> events)
                .thenConsumeWhile(e -> true)
                .verifyComplete();

        assertThat(events).extracting(LogStreamEvent::type)
                .containsExactly("status", "log", "status", "log", "end");
        assertThat(events.get(1).id()).isEqualTo("c1");
        assertThat(events.get(2).data()).isEqualTo(Map.of("status", "complete", "terminal", true));
        assertThat(((List<?>) events.get(3).data())).extracting(e -> ((LogEntry) e).getMessage()).containsExactly("c");
        assertThat(run.cursorsAsked).as("chaque lecture repart du dernier curseur livré").containsExactly(null, "c1", "c1", "c2");
    }

    @Test
    @DisplayName("journal calme : la cadence ralentit (1 s puis 3 s), sans jamais fermer un run en cours")
    void slowsDownWhenQuiet() {
        Script run = new Script();
        run.statuses.add("running");
        StepVerifier.withVirtualTime(() -> RunLogStream.of("c0", run::read, run::status, TERMINAL))
                .expectSubscription()
                .expectNextMatches(e -> e.type().equals("status"))
                .thenAwait(Duration.ofSeconds(3))
                // t = 0, 1, 2 : trois lectures vides à 1 s d'écart…
                .then(() -> assertThat(run.cursorsAsked).hasSize(3))
                .thenAwait(Duration.ofSeconds(9))
                // … puis t = 5, 8, 11 : au calme, une lecture toutes les 3 s.
                .then(() -> assertThat(run.cursorsAsked).hasSize(6))
                .thenCancel()
                .verify();
    }

    @Test
    @DisplayName("run supprimé pendant le suivi : end, pas de flux sans fin")
    void deletedRunEnds() {
        Script run = new Script();
        StepVerifier.withVirtualTime(() -> RunLogStream.of(null, run::read, run::status, TERMINAL))
                .expectNextMatches(e -> e.type().equals("end") && e.data().equals(Map.of("status", "deleted")))
                .verifyComplete();
    }

    @Test
    @DisplayName("lecture en échec (apiserver injoignable) : le flux continue avec le même curseur")
    void transientErrorsKeepTheStream() {
        Script run = new Script();
        run.statuses.add("running");
        int[] calls = {0};
        StepVerifier.withVirtualTime(() -> RunLogStream.of("c0",
                        c -> ++calls[0] == 1 ? Mono.error(new IllegalStateException("apiserver")) : run.read(c),
                        run::status, TERMINAL))
                .expectNextMatches(e -> e.type().equals("status"))
                .thenAwait(Duration.ofSeconds(2))
                .then(() -> assertThat(run.cursorsAsked).containsExactly("c0", "c0"))
                .thenCancel()
                .verify();
    }
}
