package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * What billing asks the MEASURED consumption of (ADR 0053): a run over its whole life, a workspace or an
 * endpoint over
 * the period billed by its usage line. See {@code graal.systems.system.MeasuredScope}.
 *
 * @param kind {@code run}, {@code workspace} or {@code endpoint}
 * @param id   its id
 * @param from start, inclusive ({@code null}: unbounded)
 * @param to   end, exclusive ({@code null}: unbounded)
 */
public record MeasureRequest(String kind, String id, Instant from, Instant to) {

    public static final String RUN = "run";
    public static final String WORKSPACE = "workspace";
    public static final String ENDPOINT = "endpoint";
}
