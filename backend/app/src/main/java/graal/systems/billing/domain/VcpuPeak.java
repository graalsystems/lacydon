package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The peak of ALLOCATED vCPUs over a window, all tenants together (ADR 0089, "Subscription" page). Pure
 * computation,
 * tested by {@code VcpuPeakTest}.
 *
 * <h2>Source: {@code INSTANCE} usage</h2>
 * <p>Each line says that an instance type was reserved for {@code quantity ÷ instances} minutes, {@code
 * instances}
 * times, up to its date ({@code RunUsage}: from the actual start to the end of the run; {@code UsagePeriods}:
 * the period
 * of a workspace or an endpoint, closed at shutdown and at each month change). It becomes an interval
 * {@code [date − duration, date]} of {@code vCPU of the type × instances}; the peak is the maximum of the sum of
 * the
 * open intervals (sweep, an end goes before a start at the same instant), bounded to the window.</p>
 *
 * <p>Why not the pod readings (ADR 0053): they measure what pods CONSUME, not what they reserve — and
 * the subscription is about what is allocated (decision 2). Why not the ResourceQuota: it only knows the present
 * instant. It completes the computation for what usage does not say yet (see {@code
 * SubscriptionUsageManager}).</p>
 *
 * <p>Limits: a running workload has no line yet (a run writes it when it ends, a workspace when it stops or at
 * the
 * month change); waiting pods (Pending, image pull) are not counted, the quota counts them; a usage line does
 * not say
 * on which infrastructure it ran (a run on another cluster of the customer is counted); an instance type
 * removed from the catalog no longer has a size (returned separately, never estimated).</p>
 */
final class VcpuPeak {

    private VcpuPeak() {
    }

    /**
     * @param vcpus the peak; 0 if nothing was allocated in the window; {@code null} if there is usage but none of it
     *              has a known size (unknown, not zero)
     */
    record Result(Double vcpus, Instant at, List<String> unsizedInstanceTypes) {
    }

    private record Edge(Instant at, double delta) {
    }

    static Result compute(List<InstanceUsageLine> lines, Map<String, InstanceSize> sizes, Instant from, Instant to) {
        List<Edge> edges = new ArrayList<>();
        TreeSet<String> unsized = new TreeSet<>();
        for (InstanceUsageLine line : lines) {
            if (line.created() == null || line.quantity() <= 0) {
                continue;
            }
            InstanceSize size = line.instanceType() == null ? null : sizes.get(line.instanceType());
            if (size == null) {
                if (line.instanceType() != null) {
                    unsized.add(line.instanceType());
                }
                continue;
            }
            Instant end = line.created();
            Instant start = end.minus(Duration.ofSeconds(Math.round(line.minutes() * 60d)));
            Instant clippedStart = start.isBefore(from) ? from : start;
            Instant clippedEnd = end.isAfter(to) ? to : end;
            if (!clippedEnd.isAfter(clippedStart)) {
                continue;
            }
            double vcpus = size.vcpus() * Math.max(1, line.instances());
            edges.add(new Edge(clippedStart, vcpus));
            edges.add(new Edge(clippedEnd, -vcpus));
        }
        // At the same instant, ends before starts: two workloads that follow each other do not add up.
        edges.sort(Comparator.comparing(Edge::at).thenComparingDouble(Edge::delta));
        double current = 0;
        double peak = 0;
        Instant at = null;
        for (Edge edge : edges) {
            current += edge.delta();
            if (current > peak + 1e-9) {
                peak = current;
                at = edge.at();
            }
        }
        if (edges.isEmpty() && !unsized.isEmpty()) {
            return new Result(null, null, List.copyOf(unsized));
        }
        return new Result(peak, at, List.copyOf(unsized));
    }
}
