package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * La consommation MESURÉE d'une {@link MeasureRequest} : {@code samples} relevés de pod (0 = jamais relevé, PAS « rien
 * consommé »), vCPU × heures et Gio × heures réellement consommés.
 */
public record Measured(long samples, double cpuCoreHours, double memoryGibHours) {

    public static final Measured NONE = new Measured(0, 0d, 0d);

    public boolean measured() {
        return this.samples > 0;
    }
}
