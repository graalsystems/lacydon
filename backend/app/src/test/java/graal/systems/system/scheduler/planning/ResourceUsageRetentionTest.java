package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.ResourceUsageSample;
import graal.systems.system.adapter.ResourceUsageRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La tâche de rétention de l'usage (chantier P2, 2026-10-19), contre un magasin en mémoire : leader
 * seul, heures closes seulement, ordre et bornes d'un passage, purge des relevés fins sur une
 * frontière d'heure et jamais au-delà du cumul. Le SQL (cumul exact, upsert rejouable, purge par lots)
 * est éprouvé contre un vrai PostgreSQL par {@code ResourceUsageRollupStoreTest}.
 */
class ResourceUsageRetentionTest {

    private static final Duration HOUR = Duration.ofHours(1);

    /** Un magasin en mémoire : des instants de relevés fins, et les heures cumulées. */
    static final class Store implements ResourceUsageRepositoryAdapter {
        final TreeSet<Instant> samples = new TreeSet<>();
        final TreeMap<Instant, Integer> rollUps = new TreeMap<>();
        final TreeSet<Instant> hourly = new TreeSet<>();
        final AtomicInteger calls = new AtomicInteger();
        final List<Instant> sampleCuts = new ArrayList<>();
        boolean failRollUp;

        @Override
        public Mono<Long> saveSamples(List<ResourceUsageSample> samples) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<Instant> rolledUpUntil() {
            this.calls.incrementAndGet();
            return this.hourly.isEmpty() ? Mono.empty() : Mono.just(this.hourly.last().plus(HOUR));
        }

        @Override
        public Mono<Instant> firstSampleSince(Instant from) {
            this.calls.incrementAndGet();
            return Mono.justOrEmpty(this.samples.ceiling(from));
        }

        @Override
        public Mono<Long> rollUpHour(Instant hour) {
            this.calls.incrementAndGet();
            if (this.failRollUp) {
                return Mono.error(new IllegalStateException("base indisponible"));
            }
            this.rollUps.merge(hour, 1, Integer::sum);
            long found = this.samples.subSet(hour, true, hour.plus(HOUR), false).size();
            if (found > 0) {
                this.hourly.add(hour);
            }
            return Mono.just(found);
        }

        @Override
        public Mono<Long> purgeSamplesBefore(Instant before, int limit) {
            this.calls.incrementAndGet();
            this.sampleCuts.add(before);
            return Mono.just(removeAtMost(this.samples.headSet(before, false), limit));
        }

        @Override
        public Mono<Long> purgeHourlyBefore(Instant before, int limit) {
            this.calls.incrementAndGet();
            return Mono.just(removeAtMost(this.hourly.headSet(before, false), limit));
        }

        private static long removeAtMost(NavigableSet<Instant> set, int limit) {
            long removed = 0;
            while (!set.isEmpty() && removed < limit) {
                set.pollFirst();
                removed++;
            }
            return removed;
        }
    }

    private static LeaderElection leader(boolean leader) {
        return new LeaderElection() {
            @Override
            public boolean isLeader() {
                return leader;
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.just(leader);
            }
        };
    }

    private static ResourceUsageRetention retention(Store store, boolean leader, int batchSize) {
        return new ResourceUsageRetention(store, leader(leader), Instant::now,
                Duration.ofDays(7), Duration.ofDays(90), Duration.ofMinutes(10), batchSize);
    }

    @Test
    @DisplayName("hors du leader : aucun accès au magasin")
    void onlyTheLeaderWorks() {
        Store store = new Store();
        store.samples.add(Instant.parse("2026-10-01T08:10:00Z"));
        ResourceUsageRetention.Pass pass = retention(store, false, 100).pass(Instant.parse("2026-10-19T12:00:00Z")).block();
        assertThat(pass).isEqualTo(ResourceUsageRetention.Pass.IDLE);
        assertThat(store.calls).hasValue(0);
        assertThat(store.samples).hasSize(1);
    }

    @Test
    @DisplayName("heure partielle : l'heure en cours, et celle finie depuis moins de 5 min, attendent ; elles sont cumulées au passage suivant")
    void onlyClosedHoursAreRolledUp() {
        Store store = new Store();
        store.samples.addAll(List.of(Instant.parse("2026-10-19T08:30:00Z"), Instant.parse("2026-10-19T09:10:00Z"),
                Instant.parse("2026-10-19T10:01:00Z")));
        ResourceUsageRetention retention = retention(store, true, 100);

        assertThat(retention.pass(Instant.parse("2026-10-19T10:03:00Z")).block().hoursRolledUp()).isEqualTo(1);
        assertThat(store.rollUps).containsOnlyKeys(Instant.parse("2026-10-19T08:00:00Z"));

        assertThat(retention.pass(Instant.parse("2026-10-19T10:06:00Z")).block().hoursRolledUp()).isEqualTo(1);
        assertThat(store.rollUps).containsOnlyKeys(Instant.parse("2026-10-19T08:00:00Z"), Instant.parse("2026-10-19T09:00:00Z"));
        assertThat(store.rollUps.values()).as("une heure n'est cumulée qu'une fois en marche normale").containsOnly(1);
    }

    @Test
    @DisplayName("un passage cumule au plus 24 heures, dans l'ordre, en sautant les heures vides ; le suivant reprend où il s'est arrêté")
    void rollUpIsBoundedAndResumes() {
        Store store = new Store();
        Instant first = Instant.parse("2026-10-10T00:00:00Z");
        for (int h = 0; h < 30; h++) {
            store.samples.add(first.plus(HOUR.multipliedBy(2L * h)).plusSeconds(90));
        }
        ResourceUsageRetention retention = retention(store, true, 100);
        Instant now = Instant.parse("2026-10-19T12:00:00Z");

        assertThat(retention.pass(now).block().hoursRolledUp()).isEqualTo(ResourceUsageRetention.MAX_HOURS_PER_PASS);
        assertThat(retention.pass(now).block().hoursRolledUp()).isEqualTo(6);
        assertThat(retention.pass(now).block().hoursRolledUp()).isZero();
        assertThat(store.rollUps).hasSize(30).allSatisfy((hour, times) -> assertThat(times).isEqualTo(1));
        assertThat(store.rollUps.firstKey()).isEqualTo(first);
    }

    @Test
    @DisplayName("purge des relevés fins : sur une frontière d'heure, à 7 jours, jamais au-delà de la dernière heure cumulée")
    void finePurgeIsHourAlignedAndWaitsForTheRollUp() {
        Store store = new Store();
        store.samples.addAll(List.of(Instant.parse("2026-10-12T10:10:00Z"), Instant.parse("2026-10-12T11:10:00Z"),
                Instant.parse("2026-10-12T12:10:00Z"), Instant.parse("2026-10-19T11:10:00Z")));
        ResourceUsageRetention.Pass pass = retention(store, true, 100).pass(Instant.parse("2026-10-19T12:20:00Z")).block();

        assertThat(pass.hoursRolledUp()).isEqualTo(4);
        assertThat(store.sampleCuts).containsOnly(Instant.parse("2026-10-12T12:00:00Z"));
        assertThat(pass.samplesPurged()).isEqualTo(2);
        assertThat(store.samples).as("l'heure de la coupure reste entière").containsExactly(
                Instant.parse("2026-10-12T12:10:00Z"), Instant.parse("2026-10-19T11:10:00Z"));
    }

    @Test
    @DisplayName("sans aucun cumul, aucun relevé fin n'est purgé ; un cumul en panne arrête le passage avant la purge")
    void noRollUpNoPurge() {
        Store store = new Store();
        store.samples.add(Instant.parse("2026-10-19T12:01:00Z"));
        ResourceUsageRetention.Pass pass = retention(store, true, 100).pass(Instant.parse("2026-10-19T12:20:00Z")).block();
        assertThat(pass.hoursRolledUp()).isZero();
        assertThat(store.sampleCuts).as("l'heure en cours n'est pas close : rien de cumulé, donc rien à purger").isEmpty();

        Store broken = new Store();
        broken.failRollUp = true;
        broken.samples.add(Instant.parse("2026-10-01T08:00:00Z"));
        assertThatThrownBy(() -> retention(broken, true, 100).pass(Instant.parse("2026-10-19T12:20:00Z")).block())
                .hasMessageContaining("base indisponible");
        assertThat(broken.sampleCuts).isEmpty();
        assertThat(broken.samples).hasSize(1);
    }

    @Test
    @DisplayName("purge bornée : des instructions de batch-size lignes, au plus 20 par table et par passage")
    void purgeIsBatchedAndBounded() {
        Store store = new Store();
        Instant old = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 100; i++) {
            store.hourly.add(old.plus(HOUR.multipliedBy(i)));
        }
        ResourceUsageRetention retention = retention(store, true, 2);
        Instant now = Instant.parse("2026-10-19T12:00:00Z");

        assertThat(retention.pass(now).block().hourlyPurged()).isEqualTo(2L * ResourceUsageRetention.MAX_BATCHES_PER_PASS);
        assertThat(retention.pass(now).block().hourlyPurged()).isEqualTo(40);
        assertThat(retention.pass(now).block().hourlyPurged()).isEqualTo(20);
        assertThat(store.hourly).isEmpty();
        assertThat(retention.pass(now).block().hourlyPurged()).isZero();
    }

    @Test
    @DisplayName("interval à 0 : coupé, aucun passage")
    void zeroIntervalDisables() {
        Store store = new Store();
        ResourceUsageRetention off = new ResourceUsageRetention(store, leader(true), Instant::now,
                Duration.ofDays(7), Duration.ofDays(90), Duration.ZERO, 100);
        assertThat(off.enabled()).isFalse();
        assertThat(off.pass(Instant.now()).block()).isEqualTo(ResourceUsageRetention.Pass.IDLE);
        off.start();
        assertThat(off.isRunning()).isFalse();
        assertThat(store.calls).hasValue(0);
    }
}
