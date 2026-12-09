package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * La consommation MESURÉE d'un {@link MeasuredScope} (ADR 0053 pour le relevé, ADR 0089 pour l'usage qu'on en fait) :
 * la somme, sur ses relevés, du CPU et de la mémoire de ses pods, multipliée par le pas de l'échantillonneur.
 *
 * <ul>
 *   <li>{@code samples} : le nombre de relevés de pod (lignes du relevé fin, ou leur cumul horaire). 0 = rien n'a été
 *       mesuré pour ce périmètre — pas « il n'a rien consommé » : run plus court qu'un pas, relevé coupé (403 sur
 *       {@code metrics.k8s.io}), ou relevés purgés (au-delà de 90 jours) ;</li>
 *   <li>{@code cpuCoreHours} : cœurs × heures consommés (millicœurs relevés × pas ÷ 3 600 000) ;</li>
 *   <li>{@code memoryGibHours} : Gio × heures occupés (octets relevés × pas ÷ 2³⁰ ÷ 3 600).</li>
 * </ul>
 */
public record MeasuredConsumption(long samples, double cpuCoreHours, double memoryGibHours) {

    public static final MeasuredConsumption NONE = new MeasuredConsumption(0, 0d, 0d);

    public boolean measured() {
        return this.samples > 0;
    }
}
