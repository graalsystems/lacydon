package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The MEASURED consumption of a {@link MeasuredScope} (ADR 0053 for the sampling, ADR 0089 for the use made
 * of it):
 * the sum, over its samples, of the CPU and memory of its pods, multiplied by the sampler step.
 *
 * <ul>
 *   <li>{@code samples}: the number of pod samples (rows of the fine readings, or their hourly rollup). 0 =
 *   nothing was
 *       measured for this scope — not "it consumed nothing": run shorter than a step, sampling off (403 on
 *       {@code metrics.k8s.io}), or samples purged (beyond 90 days);</li>
 *   <li>{@code cpuCoreHours}: cores × hours consumed (sampled millicores × step ÷ 3,600,000);</li>
 *   <li>{@code memoryGibHours}: GiB × hours occupied (sampled bytes × step ÷ 2³⁰ ÷ 3,600).</li>
 * </ul>
 */
public record MeasuredConsumption(long samples, double cpuCoreHours, double memoryGibHours) {

    public static final MeasuredConsumption NONE = new MeasuredConsumption(0, 0d, 0d);

    public boolean measured() {
        return this.samples > 0;
    }
}
