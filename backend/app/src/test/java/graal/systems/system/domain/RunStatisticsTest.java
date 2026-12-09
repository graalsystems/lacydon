package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunStats;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Les statistiques de service sur fenêtre (lot L5, 2026-10-21) : p50, p95, taux d'échec, dernier succès. */
class RunStatisticsTest {

    private static List<graal.systems.system.FinishedRun> ok(double... seconds) {
        return java.util.Arrays.stream(seconds).mapToObj(s -> new graal.systems.system.FinishedRun(false, s)).toList();
    }

    @Test
    @DisplayName("p50 et p95 par interpolation linéaire sur les durées triées")
    void percentiles() {
        double[] d = {10, 20, 30, 40, 50, 60, 70, 80, 90, 100};
        assertThat(RunStatistics.percentile(d, 0.50)).isCloseTo(55.0, within(1e-9));
        assertThat(RunStatistics.percentile(d, 0.95)).isCloseTo(95.5, within(1e-9));
        assertThat(RunStatistics.percentile(new double[]{42}, 0.95)).isEqualTo(42.0);
        assertThat(RunStatistics.percentile(new double[0], 0.5)).isNull();
    }

    @Test
    @DisplayName("enrich : médiane, p95, taux d'échec et dernier succès sur la fenêtre")
    void enrich() {
        List<graal.systems.system.FinishedRun> finished = new java.util.ArrayList<>(ok(10, 20, 30, 40));
        finished.add(new graal.systems.system.FinishedRun(true, 5));
        Instant last = Instant.parse("2026-10-20T10:00:00Z");
        RunStats stats = RunStatistics.enrich(new RunStats(0, 0, 0, 0, 0), 30, finished, last);
        assertThat(stats.getWindowDays()).isEqualTo(30);
        assertThat(stats.getFinishedRuns()).isEqualTo(5L);
        assertThat(stats.getDurationP50Seconds()).isEqualTo(20.0);
        assertThat(stats.getFailureRate()).isCloseTo(0.2, within(1e-9));
        assertThat(stats.getLastSuccessAt()).isEqualTo(last);
    }

    @Test
    @DisplayName("fenêtre vide : pas de percentile ni de taux, pas de division par zéro")
    void empty() {
        RunStats stats = RunStatistics.enrich(new RunStats(0, 0, 0, 0, 0), 7, List.of(), null);
        assertThat(stats.getDurationP50Seconds()).isNull();
        assertThat(stats.getDurationP95Seconds()).isNull();
        assertThat(stats.getFailureRate()).isNull();
        assertThat(stats.getFinishedRuns()).isZero();
    }

    @Test
    @DisplayName("le p95 de lenteur ne compte que les runs réussis : un échec rapide ne tire pas le seuil")
    void p95ignoresFailures() {
        List<graal.systems.system.FinishedRun> finished = new java.util.ArrayList<>(ok(100, 100, 100));
        finished.add(new graal.systems.system.FinishedRun(true, 1));
        assertThat(RunStatistics.p95OfSucceeded(finished)).isEqualTo(100.0);
        assertThat(RunStatistics.succeeded(finished)).isEqualTo(3);
    }
}
