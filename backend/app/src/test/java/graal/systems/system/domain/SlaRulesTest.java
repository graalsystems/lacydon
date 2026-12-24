package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Sla;
import graal.systems.system.adapter.SlaRepositoryAdapter.Window;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The fixed-time alert rules (lot L5, 2026-10-21): lateness, slowness, failure. */
class SlaRulesTest {

    private static final Instant NOW = Instant.parse("2026-10-21T12:00:00Z");

    private static Sla sla(Long maxAge, Double factor, Double fraction) {
        Sla s = new Sla();
        s.setMaxAgeSeconds(maxAge);
        s.setSlowFactor(factor);
        s.setTimeoutFraction(fraction);
        return s;
    }

    private static List<graal.systems.system.FinishedRun> ok(int n, double seconds) {
        return java.util.stream.IntStream.range(0, n).mapToObj(i -> new graal.systems.system.FinishedRun(false, seconds)).toList();
    }

    @Test
    @DisplayName("lateness: last success older than max_age; exactly at the limit, no alert")
    void late() {
        Sla s = sla(3600L, null, null);
        Window old = new Window(List.of(), NOW.minusSeconds(3601), false, null);
        Window edge = new Window(List.of(), NOW.minusSeconds(3600), false, null);
        assertThat(SlaRules.evaluate(s, null, old, NOW)).containsKey(SlaRules.LATE);
        assertThat(SlaRules.evaluate(s, null, edge, NOW)).isEmpty();
    }

    @Test
    @DisplayName("lateness: without any known success, no lateness alert (the failure says it)")
    void neverSucceeded() {
        Map<String, String> active = SlaRules.evaluate(sla(60L, null, null), null, new Window(List.of(), null, true, null), NOW);
        assertThat(active).containsOnlyKeys(SlaRules.FAILED);
    }

    @Test
    @DisplayName("slowness: active run longer than p95 x factor (at least 5 successes)")
    void slowFromP95() {
        Sla s = sla(null, 2.0, null);
        Window slow = new Window(ok(5, 100), NOW, false, NOW.minusSeconds(201));
        Window fine = new Window(ok(5, 100), NOW, false, NOW.minusSeconds(199));
        assertThat(SlaRules.evaluate(s, null, slow, NOW)).containsKey(SlaRules.SLOW);
        assertThat(SlaRules.evaluate(s, null, fine, NOW)).isEmpty();
    }

    @Test
    @DisplayName("slowness: under 5 successes the p95 is not reliable; the timeout (80% by default) remains the threshold")
    void slowFromTimeout() {
        Sla s = sla(null, null, null);
        Window few = new Window(ok(4, 10), NOW, false, NOW.minusSeconds(400));
        assertThat(SlaRules.evaluate(s, null, few, NOW)).isEmpty();
        assertThat(SlaRules.evaluate(s, 600L, few, NOW)).isEmpty();
        Window longer = new Window(ok(4, 10), NOW, false, NOW.minusSeconds(481));
        assertThat(SlaRules.evaluate(s, 600L, longer, NOW)).containsKey(SlaRules.SLOW);
    }

    @Test
    @DisplayName("failure: the last finished run failed; without a commitment, no rule")
    void failedAndNoSla() {
        Window failed = new Window(List.of(), NOW, true, null);
        assertThat(SlaRules.evaluate(sla(null, null, null), null, failed, NOW)).containsOnlyKeys(SlaRules.FAILED);
        assertThat(SlaRules.evaluate(null, null, failed, NOW)).isEmpty();
    }
}
