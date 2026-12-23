package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * A scope whose MEASURED consumption is wanted (ADR 0089, workstream 4: utilization rate): a run, a workspace
 * or an endpoint ({@link ResourceUsageSample#RUN}, {@link ResourceUsageSample#WORKSPACE},
 * {@link ResourceUsageSample#ENDPOINT}), over a window {@code [from, to[}.
 *
 * <p>A run is measured over its whole life ({@code from} and {@code to} null): its billable usage is written ONCE, at
 * its end, for its whole duration. A workspace or an endpoint is measured over the period that its usage row bills
 * (closed at stop and at each change of month, {@code UsagePeriods}).</p>
 *
 * @param kind {@code run}, {@code workspace} or {@code endpoint}
 * @param id   the identifier of the run, workspace or endpoint
 * @param from start inclusive, {@code null} = unbounded
 * @param to   end exclusive, {@code null} = unbounded
 */
public record MeasuredScope(String kind, String id, Instant from, Instant to) {
}
