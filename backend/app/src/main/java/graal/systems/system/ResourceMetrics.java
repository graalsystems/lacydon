package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The series served by the contract's {@code metrics} operations (ADR 0053), and the bounds of a
 * request.
 *
 * <ul>
 *   <li>{@value #CPU}: pod CPU usage, in <strong>cores</strong> (sum of the pods of the scope,
 *       averaged over the step);</li>
 *   <li>{@value #MEMORY}: the pods' working set, in <strong>MiB</strong>.</li>
 * </ul>
 *
 * <p>These are the two quantities of the {@code metrics.k8s.io} API, present on any cluster that carries
 * metrics-server (k3s embeds it). The legacy disk and network series ({@code fs.*}, {@code net.*})
 * came from VictoriaMetrics: they answer 400 saying so, never an empty curve that would lie.</p>
 */
public final class ResourceMetrics {

    public static final String CPU = "cpu";
    public static final String MEMORY = "memory";
    public static final List<String> NAMES = List.of(CPU, MEMORY);

    /** At most this number of points per series: beyond it, samples are averaged over a longer step. */
    public static final int MAX_POINTS = 500;
    /** Maximum window of a request. */
    public static final Duration MAX_WINDOW = Duration.ofDays(31);

    private ResourceMetrics() {
    }

    /** The series name, normalized; 400 if it is not served. */
    public static String require(String metric) {
        String name = metric == null ? "" : metric.trim().toLowerCase(java.util.Locale.ROOT);
        if (!NAMES.contains(name)) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("metric", "one of " + String.join(", ", NAMES), String.valueOf(metric));
        }
        return name;
    }

    /** The {@code [from, to]} window, checked: in order, and no longer than {@link #MAX_WINDOW}. */
    public static void requireWindow(Instant from, Instant to) {
        if (from == null || to == null || from.isAfter(to)) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("from", "an instant before `to`", String.valueOf(from));
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("to", "at most " + MAX_WINDOW.toDays() + " days after `from`", String.valueOf(to));
        }
    }

    /** The aggregation step: that of the sampler, lengthened to stay under {@link #MAX_POINTS}. */
    public static Duration step(Instant from, Instant to, Duration samplingInterval) {
        long window = Math.max(1, Duration.between(from, to).toSeconds());
        long minimum = Math.max(1, samplingInterval.toSeconds());
        return Duration.ofSeconds(Math.max(minimum, (window + MAX_POINTS - 1) / MAX_POINTS));
    }
}
