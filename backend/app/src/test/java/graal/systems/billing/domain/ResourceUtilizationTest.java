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

/** ADR 0089, workstream 4: the utilization rate, load by load ({@link ResourceUtilization}). */
class ResourceUtilizationTest {

    static final Instant END = Instant.parse("2026-10-20T12:00:00Z");
    /** 4 vCPU, 16 GiB. */
    static final Map<String, InstanceSize> SIZES = Map.of("m.large", new InstanceSize(4, 16), "s.small", new InstanceSize(1, 2));

    static InstanceUsageLine run(String project, String run, String type, long minutes, int instances) {
        return new InstanceUsageLine("t", project, run, null, null, type, minutes * instances, instances, END);
    }

    static InstanceUsageLine workspace(String project, String workspace, long minutes) {
        return new InstanceUsageLine("t", project, null, workspace, null, "s.small", minutes, 1, END.minusMillis(1));
    }

    @Test
    @DisplayName("a run: the allocated (vCPU × hours) set against ITS consumption, rate and coverage")
    void oneRun() {
        // 120 minutes of m.large = 8 vCPU·h, 32 GiB·h allocated; 2 vCPU·h and 8 GiB·h consumed.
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
    @DisplayName("two instance types of the same run share ONE measurement; instances × duration")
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
    @DisplayName("a load WITHOUT a reading is not a 0% load: outside the rate, counted in the coverage")
    void unmeasuredIsNotZero() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(
                run("p1", "r1", "m.large", 60, 1),    // 4 vCPU·h, measured
                run("p1", "r2", "m.large", 180, 1)),  // 12 vCPU·h, never read
                SIZES);
        ResourceUtilization.Utilization u = plan.result(List.of(new Measured(5, 1, 4), Measured.NONE)).get("p1");
        assertThat(u.cpuAllocatedCoreHours()).isEqualByComparingTo("16");
        assertThat(u.cpuUsedCoreHours()).isEqualByComparingTo("1");
        assertThat(u.cpuUtilization()).as("1 ÷ 4, not 1 ÷ 16").isEqualByComparingTo("0.25");
        assertThat(u.coverage()).isEqualByComparingTo("0.25");
    }

    @Test
    @DisplayName("nothing measured: allocated known, used and rate unknown (null), coverage 0")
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
    @DisplayName("a workspace is measured over the period that its line invoices: [end − duration, end[")
    void workspacePeriod() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(workspace("p1", "w1", 90)), SIZES);
        assertThat(plan.requests()).containsExactly(new MeasureRequest("workspace", "w1", END.minusSeconds(90 * 60), END));
    }

    @Test
    @DisplayName("instance type outside the catalog: neither allocated nor measurement requested (its size is not made up); usage without a project set apart")
    void unknownTypeAndNoProject() {
        ResourceUtilization.Plan plan = ResourceUtilization.plan(List.of(
                run("p1", "r1", "retire", 60, 1),
                new InstanceUsageLine("t", null, null, null, null, "s.small", 60, 1, END)),  // managed stream: no measurable load
                SIZES);
        assertThat(plan.requests()).isEmpty();
        Map<String, ResourceUtilization.Utilization> result = plan.result(List.of());
        assertThat(result).doesNotContainKey("p1");
        assertThat(result.get(null).cpuAllocatedCoreHours()).isEqualByComparingTo("1");
        assertThat(result.get(null).cpuUtilization()).isNull();
    }
}
