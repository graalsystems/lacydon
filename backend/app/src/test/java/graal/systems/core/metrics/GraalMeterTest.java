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

/** The catalog of business metrics: fixed keys, a caller cannot add any. */
class GraalMeterTest {

    @Test
    @DisplayName("the values are set in the order of the declared keys; an absent value becomes “unknown”")
    void tagsFollowTheDeclaredKeys() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GraalMeter.RUNS_LAUNCHED.counter(registry, "spark", null).increment();

        assertThat(registry.get("graal.runs.launched").tag("type", "spark").tag("outcome", "unknown").counter().count()).isEqualTo(1);
    }

    @Test
    @DisplayName("a number of values different from the number of keys is refused: no key added on the sly")
    void wrongArityIsRefused() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> GraalMeter.RUNS_LAUNCHED.counter(registry, "spark")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GraalMeter.AGENT_DECISIONS.counter(registry, "allow", "tenant-a")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a counter cannot be built as a timer, nor the reverse")
    void kindIsChecked() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> GraalMeter.RUNS_DURATION.counter(registry, "spark", "complete")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> GraalMeter.RUNS_LAUNCHED.timer(registry, "spark", "scheduled")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("run durations have fixed thresholds (1 min to 4 h), not a full histogram")
    void runTimersHaveFixedThresholds() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GraalMeter.RUNS_DURATION.timer(registry, "spark", "complete").record(Duration.ofMinutes(3));

        var buckets = registry.get("graal.runs.duration").timer().takeSnapshot().histogramCounts();
        assertThat(Arrays.stream(buckets).map(b -> Duration.ofNanos((long) b.bucket()))).containsExactly(
                Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1), Duration.ofHours(4));
    }

    @Test
    @DisplayName("the default registry records nothing and throws nothing")
    void noopRegistersNothingVisible() {
        GraalMeter.RUNS_LAUNCHED.counter(GraalMeter.noop(), "spark", "scheduled").increment();
        assertThat(GraalMeter.noop().find("graal.runs.launched").counter().count()).isZero();
    }

    @Test
    @DisplayName("unique names, all under graal.*; no key names a tenant, a project, a job, a run or a user")
    void catalogueIsLowCardinality() {
        Set<String> names = Arrays.stream(GraalMeter.values()).map(GraalMeter::meterName).collect(Collectors.toSet());
        assertThat(names).hasSize(GraalMeter.values().length).allMatch(n -> n.startsWith("graal."));
        for (GraalMeter meter : GraalMeter.values()) {
            if (meter.boundedPerJob()) {
                // The declared exception: per-job series of service monitoring, bounded by max-series (lot L5).
                assertThat(meter.tagKeys()).as(meter.meterName()).containsExactly("tenant", "project", "job");
                continue;
            }
            assertThat(meter.tagKeys()).as(meter.meterName()).noneMatch(MeterTagRules::forbidden);
        }
    }
}
