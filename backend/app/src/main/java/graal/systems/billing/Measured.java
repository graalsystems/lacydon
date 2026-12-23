package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The MEASURED consumption of a {@link MeasureRequest}: {@code samples} pod readings (0 = never measured, NOT
 * "nothing
 * consumed"), vCPU × hours and GiB × hours actually consumed.
 */
public record Measured(long samples, double cpuCoreHours, double memoryGibHours) {

    public static final Measured NONE = new Measured(0, 0d, 0d);

    public boolean measured() {
        return this.samples > 0;
    }
}
