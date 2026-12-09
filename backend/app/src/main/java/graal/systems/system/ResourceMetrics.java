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
 * Les séries que servent les opérations {@code metrics} du contrat (ADR 0053), et les bornes d'une
 * requête.
 *
 * <ul>
 *   <li>{@value #CPU} : l'usage CPU des pods, en <strong>cœurs</strong> (somme des pods du périmètre,
 *       moyenne sur le pas) ;</li>
 *   <li>{@value #MEMORY} : le working set des pods, en <strong>Mio</strong>.</li>
 * </ul>
 *
 * <p>Ce sont les deux grandeurs de l'API {@code metrics.k8s.io}, présente sur tout cluster qui porte
 * metrics-server (k3s l'embarque). Les séries disque et réseau du legacy ({@code fs.*}, {@code net.*})
 * venaient de VictoriaMetrics : elles répondent 400 en le disant, jamais une courbe vide qui mentirait.</p>
 */
public final class ResourceMetrics {

    public static final String CPU = "cpu";
    public static final String MEMORY = "memory";
    public static final List<String> NAMES = List.of(CPU, MEMORY);

    /** Au plus ce nombre de points par série : au-delà, les relevés sont moyennés par pas plus long. */
    public static final int MAX_POINTS = 500;
    /** Fenêtre maximale d'une requête. */
    public static final Duration MAX_WINDOW = Duration.ofDays(31);

    private ResourceMetrics() {
    }

    /** Le nom de la série, normalisé ; 400 s'il n'est pas servi. */
    public static String require(String metric) {
        String name = metric == null ? "" : metric.trim().toLowerCase(java.util.Locale.ROOT);
        if (!NAMES.contains(name)) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("metric", "one of " + String.join(", ", NAMES), String.valueOf(metric));
        }
        return name;
    }

    /** La fenêtre {@code [from, to]}, vérifiée : dans l'ordre, et pas plus longue que {@link #MAX_WINDOW}. */
    public static void requireWindow(Instant from, Instant to) {
        if (from == null || to == null || from.isAfter(to)) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("from", "an instant before `to`", String.valueOf(from));
        }
        if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("to", "at most " + MAX_WINDOW.toDays() + " days after `from`", String.valueOf(to));
        }
    }

    /** Le pas d'agrégation : celui de l'échantillonneur, allongé pour rester sous {@link #MAX_POINTS}. */
    public static Duration step(Instant from, Instant to, Duration samplingInterval) {
        long window = Math.max(1, Duration.between(from, to).toSeconds());
        long minimum = Math.max(1, samplingInterval.toSeconds());
        return Duration.ofSeconds(Math.max(minimum, (window + MAX_POINTS - 1) / MAX_POINTS));
    }
}
