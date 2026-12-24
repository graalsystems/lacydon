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

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The utilization rate of a project: what its workloads CONSUMED (pod readings, ADR 0053) divided by what they
 * RESERVED ({@code INSTANCE} usage, the billed unit, ADR 0089 decision 2). Pure computation, tested by
 * {@code ResourceUtilizationTest}.
 *
 * <h2>Attachment: workload by workload, not window against window</h2>
 * <p>A usage line is dated at the END of what it bills (end of the run; end of the period of a workspace or an
 * endpoint, closed at shutdown and at each month change). Comparing "what is allocated and dated in the window"
 * with
 * "what is measured in the window" would mix different things: a workspace running since the 1st is measured but
 * not yet
 * allocated (rate &gt; 100 %), a run started before the window is allocated in full but measured in part. Each
 * line is
 * therefore set against the measurement of ITS workload:</p>
 * <ul>
 *   <li>a line carrying {@code run_id}: the consumption of the run over its whole life (the reading carries the
 *       {@code run_id} label; several lines of the same run — several instance types — share its
 *       measurement);</li>
 *   <li>{@code endpoint_id} or {@code workspace_id}: the consumption of the endpoint or workspace over
 *       {@code [end − duration, end[}, the period that the line bills;</li>
 *   <li>any other line (stream, managed warehouse, usage entered by hand): allocated, never measured — the
 *   readings
 *       only know runs, workspaces and endpoints.</li>
 * </ul>
 *
 * <h2>What is returned, per project</h2>
 * <ul>
 *   <li><strong>allocated</strong>: vCPU × hours (and GiB × hours) of ALL the project's lines whose instance
 *   type
 *       is in the catalog — the same usage as the amount;</li>
 *   <li><strong>used</strong>: the measured consumption of the workloads that have at least one reading; absent
 *   if
 *       none;</li>
 *   <li><strong>rate</strong>: used ÷ allocated OF THOSE SAME WORKLOADS (never ÷ the total allocated: a workload
 *   without
 *       a reading is not a workload at 0 %); absent if nothing is measured;</li>
 *   <li><strong>coverage</strong>: the share of allocated vCPU × hours that has a measurement. A rate over 10 %
 *   of the
 *       allocated amount reads differently from a rate over 100 %.</li>
 * </ul>
 *
 * <p>A line whose instance type is no longer in the catalog goes nowhere: its size is unknown, it is not
 * made up (the scheduler, for its part, takes 1 vCPU / 1 GiB by default — {@code RunFootprint}).</p>
 */
final class ResourceUtilization {

    private ResourceUtilization() {
    }

    /** The rate of a project; each {@code null} field = unknown. */
    record Utilization(BigDecimal cpuAllocatedCoreHours, BigDecimal cpuUsedCoreHours, BigDecimal cpuUtilization,
                       BigDecimal memoryAllocatedGbHours, BigDecimal memoryUsedGbHours, BigDecimal memoryUtilization,
                       BigDecimal coverage) {
    }

    /** What is allocated to a workload (sum of its lines) and the project that carries it. */
    private static final class Allocation {
        final String projectId;
        double cpu;
        double memory;

        Allocation(String projectId) {
            this.projectId = projectId;
        }
    }

    /** The plan of a computation: the measurements to request, then {@link #result} when they are there. */
    static final class Plan {
        private final Map<MeasureRequest, Allocation> measurable = new LinkedHashMap<>();
        /** What is allocated by ALL the sized lines, per project ({@code null} = no project). */
        private final Map<String, double[]> allocated = new HashMap<>();

        List<MeasureRequest> requests() {
            return new ArrayList<>(this.measurable.keySet());
        }

        /** The rate of each project ({@code null} = usage without project), measurements in {@link #requests} order. */
        Map<String, Utilization> result(List<Measured> measured) {
            Map<String, double[]> used = new HashMap<>(); // measured allocated cpu, used cpu, measured allocated mem, used mem
            int i = 0;
            for (Allocation allocation : this.measurable.values()) {
                Measured m = measured != null && i < measured.size() ? measured.get(i) : Measured.NONE;
                i++;
                if (m == null || !m.measured()) {
                    continue;
                }
                double[] u = used.computeIfAbsent(allocation.projectId, k -> new double[4]);
                u[0] += allocation.cpu;
                u[1] += m.cpuCoreHours();
                u[2] += allocation.memory;
                u[3] += m.memoryGibHours();
            }
            Map<String, Utilization> result = new HashMap<>();
            this.allocated.forEach((project, a) -> {
                double[] u = used.get(project);
                boolean any = u != null;
                result.put(project, new Utilization(
                        hours(a[0]),
                        any ? hours(u[1]) : null,
                        any ? ratio(u[1], u[0]) : null,
                        hours(a[1]),
                        any ? hours(u[3]) : null,
                        any ? ratio(u[3], u[2]) : null,
                        any ? ratio(u[0], a[0]) : (a[0] > 0 ? BigDecimal.ZERO.setScale(4) : null)));
            });
            return result;
        }
    }

    /** What has to be measured for these lines, and what is allocated to each project. */
    static Plan plan(List<InstanceUsageLine> lines, Map<String, InstanceSize> sizes) {
        Plan plan = new Plan();
        for (InstanceUsageLine line : lines) {
            InstanceSize size = line.instanceType() == null ? null : sizes.get(line.instanceType());
            if (size == null || line.quantity() <= 0) {
                continue;
            }
            double cpu = size.vcpus() * line.quantity() / 60d;
            double memory = size.memoryGib() * line.quantity() / 60d;
            double[] a = plan.allocated.computeIfAbsent(line.projectId(), k -> new double[2]);
            a[0] += cpu;
            a[1] += memory;
            MeasureRequest request = requestFor(line);
            if (request != null) {
                Allocation allocation = plan.measurable.computeIfAbsent(request, k -> new Allocation(line.projectId()));
                allocation.cpu += cpu;
                allocation.memory += memory;
            }
        }
        return plan;
    }

    /** The measurement that answers this line, or {@code null} if the readings do not know its workload. */
    static MeasureRequest requestFor(InstanceUsageLine line) {
        if (notBlank(line.runId())) {
            return new MeasureRequest(MeasureRequest.RUN, line.runId(), null, null);
        }
        String kind = notBlank(line.endpointId()) ? MeasureRequest.ENDPOINT : notBlank(line.workspaceId()) ? MeasureRequest.WORKSPACE : null;
        if (kind == null || line.created() == null) {
            return null;
        }
        // UsagePeriods dates the line at the end of its period − 1 ms; the duration is quantity ÷ instances minutes.
        java.time.Instant end = line.created().plusMillis(1);
        java.time.Instant start = end.minus(Duration.ofSeconds(Math.round(line.minutes() * 60d)));
        return new MeasureRequest(kind, MeasureRequest.ENDPOINT.equals(kind) ? line.endpointId() : line.workspaceId(), start, end);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    static BigDecimal hours(double value) {
        return BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP);
    }

    static BigDecimal ratio(double numerator, double denominator) {
        if (denominator <= 0) {
            return null;
        }
        return BigDecimal.valueOf(numerator / denominator).setScale(4, RoundingMode.HALF_UP);
    }
}
