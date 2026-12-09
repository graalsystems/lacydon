package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Un point d'une série d'usage (ADR 0053).
 *
 * <p>{@code resolution} (ajout additif du 2026-10-19) : absente quand le point moyenne des relevés
 * fins (un par pas de l'échantillonneur), {@value #HOUR} quand il vient du cumul horaire gardé
 * au-delà de {@code graal.usage.retention.fine}. {@code NON_NULL} : une série entièrement fine
 * s'écrit octet pour octet comme avant (ADR 0014).</p>
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class Metric {

    /** Le point vient du cumul horaire ({@code s_system.resource_usage_hourly}). */
    public static final String HOUR = "hour";

    private Instant at;
    private double value;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String resolution;

    public Metric(Instant at, double value) {
        this(at, value, null);
    }
}
