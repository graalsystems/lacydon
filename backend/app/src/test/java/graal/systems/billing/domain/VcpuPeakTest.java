package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0089, chantier 5 : le pic des vCPU alloués ({@link VcpuPeak}). */
class VcpuPeakTest {

    static final Instant FROM = Instant.parse("2026-10-01T00:00:00Z");
    static final Instant TO = Instant.parse("2026-10-31T00:00:00Z");
    static final Map<String, InstanceSize> SIZES = Map.of("m.large", new InstanceSize(4, 16), "s.small", new InstanceSize(1, 2));

    /** Une ligne qui finit à {@code end} et dure {@code minutes}, sur {@code instances} instances. */
    static InstanceUsageLine line(String tenant, String type, String end, long minutes, int instances) {
        return new InstanceUsageLine(tenant, null, null, null, null, type, minutes * instances, instances, Instant.parse(end));
    }

    @Test
    @DisplayName("deux charges qui se chevauchent s'additionnent, tous locataires confondus ; instances × vCPU")
    void overlapping() {
        VcpuPeak.Result r = VcpuPeak.compute(List.of(
                line("a", "m.large", "2026-10-10T12:00:00Z", 120, 1),   // 10:00 → 12:00, 4 vCPU
                line("b", "s.small", "2026-10-10T11:30:00Z", 60, 3)),   // 10:30 → 11:30, 3 vCPU
                SIZES, FROM, TO);
        assertThat(r.vcpus()).isEqualTo(7d);
        assertThat(r.at()).isEqualTo(Instant.parse("2026-10-10T10:30:00Z"));
    }

    @Test
    @DisplayName("une charge qui finit quand l'autre commence ne se cumule pas avec elle")
    void successiveDoNotAdd() {
        VcpuPeak.Result r = VcpuPeak.compute(List.of(
                line("a", "m.large", "2026-10-10T12:00:00Z", 60, 1),
                line("a", "m.large", "2026-10-10T13:00:00Z", 60, 1)),
                SIZES, FROM, TO);
        assertThat(r.vcpus()).isEqualTo(4d);
    }

    @Test
    @DisplayName("bornée à la fenêtre ; rien d'alloué = 0 ; seulement des types inconnus = inconnu (null), nommés")
    void windowAndUnknown() {
        assertThat(VcpuPeak.compute(List.of(line("a", "m.large", "2026-09-10T12:00:00Z", 60, 1)), SIZES, FROM, TO).vcpus())
                .as("hors fenêtre").isEqualTo(0d);
        assertThat(VcpuPeak.compute(List.of(), SIZES, FROM, TO).vcpus()).isEqualTo(0d);
        VcpuPeak.Result unknown = VcpuPeak.compute(List.of(line("a", "retire", "2026-10-10T12:00:00Z", 60, 1)), SIZES, FROM, TO);
        assertThat(unknown.vcpus()).isNull();
        assertThat(unknown.unsizedInstanceTypes()).containsExactly("retire");
        // Une charge commencée avant la fenêtre compte à partir de son début.
        VcpuPeak.Result straddling = VcpuPeak.compute(List.of(line("a", "m.large", "2026-10-01T01:00:00Z", 120, 2)), SIZES, FROM, TO);
        assertThat(straddling.vcpus()).isEqualTo(8d);
        assertThat(straddling.at()).isEqualTo(FROM);
    }
}
