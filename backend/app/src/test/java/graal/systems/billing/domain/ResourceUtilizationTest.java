package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;
import graal.systems.billing.MeasureRequest;
import graal.systems.billing.Measured;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR 0089, chantier 4 : le taux d'utilisation, charge par charge ({@link ResourceUtilization}). */
class ResourceUtilizationTest {

    static final Instant END = Instant.parse("2026-10-20T12:00:00Z");
    /** 4 vCPU, 16 Gio. */
    static final Map<String, InstanceSize> SIZES = Map.of("m.large", new InstanceSize(4, 16), "s.small", new InstanceSize(1, 2));

    static InstanceUsageLine run(String project, String run, String type, long minutes, int instances) {
        return new InstanceUsageLine("t", project, run, null, null, type, minutes * instances, instances, END);
    }

    static InstanceUsageLine workspace(String project, String workspace, long minutes) {
        return new InstanceUsageLine("t", project, null, workspace, null, "s.small", minutes, 1, END.minusMillis(1));
    }

    @Test
    @DisplayName("un run : l'alloué (vCPU × heures) en regard de SA consommation, taux et couverture")
    void oneRun() {
        // 120 minutes de m.large = 8 vCPU·h, 32 Gio·h alloués ; 2 vCPU·h et 8 Gio·h consommés.
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(run("p1", "r1", "m.large", 120, 1)), SIZES);
        assertThat(plan.requests()).containsExactly(new MeasureRequest("run", "r1", null, null));
        ResourceUtilization.Utilization u = plan.result(List.of(new Measured(240, 2, 8))).get("p1");
        assertThat(u.cpuAllocatedCoreHours()).isEqualByComparingTo("8");
        assertThat(u.cpuUsedCoreHours()).isEqualByComparingTo("2");
        assertThat(u.cpuUtilization()).isEqualByComparingTo("0.25");
        assertThat(u.memoryAllocatedGbHours()).isEqualByComparingTo("32");
        assertThat(u.memoryUtilization()).isEqualByComparingTo("0.25");
        assertThat(u.coverage()).isEqualByComparingTo("1");
    }

    @Test
    @DisplayName("deux types d'instance d'un même run partagent UNE mesure ; instances × durée")
    void oneRunTwoTypes() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(
                run("p1", "r1", "m.large", 60, 1),   // 4 vCPU·h
                run("p1", "r1", "s.small", 60, 3)),  // 3 instances × 1 vCPU × 1 h = 3 vCPU·h
                SIZES);
        assertThat(plan.requests()).hasSize(1);
        ResourceUtilization.Utilization u = plan.result(List.of(new Measured(10, 3.5, 1))).get("p1");
        assertThat(u.cpuAllocatedCoreHours()).isEqualByComparingTo("7");
        assertThat(u.cpuUtilization()).isEqualByComparingTo("0.5");
    }

    @Test
    @DisplayName("une charge SANS relevé n'est pas une charge à 0 % : hors du taux, comptée dans la couverture")
    void unmeasuredIsNotZero() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(
                run("p1", "r1", "m.large", 60, 1),    // 4 vCPU·h, mesuré
                run("p1", "r2", "m.large", 180, 1)),  // 12 vCPU·h, jamais relevé
                SIZES);
        ResourceUtilization.Utilization u = plan.result(List.of(new Measured(5, 1, 4), Measured.NONE)).get("p1");
        assertThat(u.cpuAllocatedCoreHours()).isEqualByComparingTo("16");
        assertThat(u.cpuUsedCoreHours()).isEqualByComparingTo("1");
        assertThat(u.cpuUtilization()).as("1 ÷ 4, pas 1 ÷ 16").isEqualByComparingTo("0.25");
        assertThat(u.coverage()).isEqualByComparingTo("0.25");
    }

    @Test
    @DisplayName("rien de mesuré : alloué connu, utilisé et taux inconnus (null), couverture 0")
    void nothingMeasured() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(run("p1", "r1", "m.large", 60, 1)), SIZES);
        ResourceUtilization.Utilization u = plan.result(List.of(Measured.NONE)).get("p1");
        assertThat(u.cpuAllocatedCoreHours()).isEqualByComparingTo("4");
        assertThat(u.cpuUsedCoreHours()).isNull();
        assertThat(u.cpuUtilization()).isNull();
        assertThat(u.memoryUtilization()).isNull();
        assertThat(u.coverage()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("un espace se mesure sur la période que sa ligne facture : [fin − durée, fin[")
    void workspacePeriod() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(workspace("p1", "w1", 90)), SIZES);
        assertThat(plan.requests()).containsExactly(new MeasureRequest("workspace", "w1", END.minusSeconds(90 * 60), END));
    }

    @Test
    @DisplayName("type d'instance hors catalogue : ni alloué, ni mesure demandée (on n'invente pas sa taille) ; usage sans projet à part")
    void unknownTypeAndNoProject() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(
                run("p1", "r1", "retire", 60, 1),
                new InstanceUsageLine("t", null, null, null, null, "s.small", 60, 1, END)),  // flux géré : sans charge mesurable
                SIZES);
        assertThat(plan.requests()).isEmpty();
        Map<String, ResourceUtilization.Utilization> result = plan.result(List.of());
        assertThat(result).doesNotContainKey("p1");
        assertThat(result.get(null).cpuAllocatedCoreHours()).isEqualByComparingTo("1");
        assertThat(result.get(null).cpuUtilization()).isNull();
    }
}
