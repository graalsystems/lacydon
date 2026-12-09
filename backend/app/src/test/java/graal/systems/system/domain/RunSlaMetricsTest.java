package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter.LastSuccess;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Les métriques de run (lot L5, 2026-10-21) : durée, dernier succès, cardinalité bornée. */
class RunSlaMetricsTest {

    private static final Instant T0 = Instant.parse("2026-10-21T10:00:00Z");

    private final MeterRegistry registry = new SimpleMeterRegistry();

    private RunSlaMetrics metrics(int maxSeries) {
        return new RunSlaMetrics(this.registry, Mockito.mock(SlaRepositoryAdapter.class), maxSeries, Duration.ofMinutes(1));
    }

    @Test
    @DisplayName("un run terminé alimente le timer graal.run.duration, tags tenant/project/job")
    void timer() {
        RunSlaMetrics m = metrics(10);
        m.recordRun("t1", "p1", "j1", "complete", T0, T0.plusSeconds(30));
        var timer = this.registry.get("graal.run.duration").tags("tenant", "t1", "project", "p1", "job", "j1").timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(30.0);
    }

    @Test
    @DisplayName("un statut non terminal n'enregistre rien")
    void nonTerminal() {
        RunSlaMetrics m = metrics(10);
        m.recordRun("t1", "p1", "j1", "running", T0, T0.plusSeconds(30));
        m.recordRun("t1", "p1", "j1", "complete", null, T0);
        assertThat(this.registry.find("graal.run.duration").timers()).isEmpty();
    }

    @Test
    @DisplayName("cardinalité bornée : au-delà de max-series, tout va dans la série _other")
    void bounded() {
        RunSlaMetrics m = metrics(2);
        for (int i = 0; i < 5; i++) {
            m.recordRun("t", "p", "job" + i, "failed", T0, T0.plusSeconds(1));
        }
        assertThat(this.registry.find("graal.run.duration").timers()).hasSize(3);
        var other = this.registry.get("graal.run.duration").tags("job", "_other").timer();
        assertThat(other.count()).isEqualTo(3);
    }

    @Test
    @DisplayName("jauge du dernier succès en secondes Unix ; un job disparu sort à l'actualisation")
    void gauge() {
        RunSlaMetrics m = metrics(10);
        m.publish(List.of(new LastSuccess("t1", "p1", "j1", T0), new LastSuccess("t1", "p1", "j2", T0.plusSeconds(60))));
        assertThat(this.registry.get(RunSlaMetrics.LAST_SUCCESS).tags("job", "j1").gauge().value())
                .isEqualTo((double) T0.getEpochSecond());
        m.publish(List.of(new LastSuccess("t1", "p1", "j2", T0.plusSeconds(60))));
        assertThat(this.registry.find(RunSlaMetrics.LAST_SUCCESS).tags("job", "j1").gauge()).isNull();
        assertThat(this.registry.find(RunSlaMetrics.LAST_SUCCESS).tags("job", "j2").gauge()).isNotNull();
    }
}
