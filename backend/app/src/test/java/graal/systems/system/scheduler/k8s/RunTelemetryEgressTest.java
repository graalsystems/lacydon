package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** F9.8: a run collector without an egress-cidrs entry covering it is reported at startup. */
class RunTelemetryEgressTest {

    private static Function<String, List<InetAddress>> resolvesTo(String ip) {
        return host -> {
            try {
                return List.of(InetAddress.getByName(ip));
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    @Test
    @DisplayName("covered (CIDR and port): nothing; port missing or other network: WARN with the entry to add")
    void coverage() {
        var cidrs = RunNetworkPolicies.parseCidrs("10.0.40.0/24:4318,10.0.0.1/32:443");
        assertThat(RunTelemetryEgress.problem("http://otel.observability.svc:4318", true, cidrs, resolvesTo("10.0.40.12"))).isEmpty();
        assertThat(RunTelemetryEgress.problem("http://otel.observability.svc:4317", true, cidrs, resolvesTo("10.0.40.12")))
                .hasValueSatisfying(m -> assertThat(m).contains("10.0.40.12:4317").contains("10.0.40.12/32:4317"));
        assertThat(RunTelemetryEgress.problem("https://collector.example", true, cidrs, resolvesTo("10.0.0.1"))).isEmpty();
        assertThat(RunTelemetryEgress.problem("http://172.16.0.9:4318", true, cidrs, resolvesTo("172.16.0.9"))).isPresent();
    }

    @Test
    @DisplayName("no collector, or runs NetworkPolicy off: nothing to say; unresolved host: we say so")
    void nothingToCheckOrUnresolvable() {
        assertThat(RunTelemetryEgress.problem("", true, List.of(), resolvesTo("10.0.0.1"))).isEmpty();
        assertThat(RunTelemetryEgress.problem("http://otel:4318", false, List.of(), resolvesTo("10.0.0.1"))).isEmpty();
        assertThat(RunTelemetryEgress.problem("http://otel:4318", true, List.of(), host -> List.of()))
                .hasValueSatisfying(m -> assertThat(m).contains("does not resolve"));
        assertThat(RunTelemetryEgress.contains("10.42.0.0/16", resolvesTo("10.42.7.9").apply("x").getFirst())).isTrue();
        assertThat(RunTelemetryEgress.contains("fd00::/8", resolvesTo("fd12::1").apply("x").getFirst())).isTrue();
        assertThat(RunTelemetryEgress.contains("10.42.0.0/16", resolvesTo("fd12::1").apply("x").getFirst())).isFalse();
    }
}
