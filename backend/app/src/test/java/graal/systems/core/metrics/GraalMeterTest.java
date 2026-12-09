package graal.systems.core.metrics;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Le catalogue des métriques métier : des clés fixées, un appelant ne peut pas en ajouter. */
class GraalMeterTest {

    @Test
    @DisplayName("les valeurs se posent dans l'ordre des clés déclarées ; une valeur absente devient « unknown »")
    void tagsFollowTheDeclaredKeys() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GraalMeter.RUNS_LAUNCHED.counter(registry, "spark", null).increment();

        assertThat(registry.get("graal.runs.launched").tag("type", "spark").tag("outcome", "unknown").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("un nombre de valeurs différent du nombre de clés est refusé : pas de clé ajoutée en douce")
    void wrongArityIsRefused() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> GraalMeter.RUNS_LAUNCHED.counter(registry, "spark")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GraalMeter.AGENT_DECISIONS.counter(registry, "allow", "tenant-a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("un compteur ne se construit pas en minuteur, ni l'inverse")
    void kindIsChecked() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> GraalMeter.RUNS_DURATION.counter(registry, "spark", "complete")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> GraalMeter.RUNS_LAUNCHED.timer(registry, "spark", "scheduled")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("les durées de run ont des seuils fixes (1 min à 4 h), pas un histogramme complet")
    void runTimersHaveFixedThresholds() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GraalMeter.RUNS_DURATION.timer(registry, "spark", "complete").record(Duration.ofMinutes(3));

        var buckets = registry.get("graal.runs.duration").timer().takeSnapshot().histogramCounts();
        assertThat(Arrays.stream(buckets).map(b -> Duration.ofNanos((long) b.bucket()))).containsExactly(
                Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(4));
    }

    @Test
    @DisplayName("le registre par défaut n'enregistre rien et ne lève rien")
    void noopRegistersNothingVisible() {
        GraalMeter.RUNS_LAUNCHED.counter(GraalMeter.noop(), "spark", "scheduled").increment();
        assertThat(GraalMeter.noop().find("graal.runs.launched").counter().count()).isZero();
    }

    @Test
    @DisplayName("noms uniques, tous sous graal.* ; aucune clé ne nomme un locataire, un projet, un job, un run ou un utilisateur")
    void catalogueIsLowCardinality() {
        Set<String> names = Arrays.stream(GraalMeter.values()).map(GraalMeter::meterName).collect(Collectors.toSet());
        assertThat(names).hasSize(GraalMeter.values().length).allMatch(n -> n.startsWith("graal."));
        for (GraalMeter meter : GraalMeter.values()) {
            if (meter.boundedPerJob()) {
                // L'exception déclarée : séries par job du suivi de service, bornées par max-series (lot L5).
                assertThat(meter.tagKeys()).as(meter.meterName()).containsExactly("tenant", "project", "job");
                continue;
            }
            assertThat(meter.tagKeys()).as(meter.meterName()).noneMatch(MeterTagRules::forbidden);
        }
    }
}
