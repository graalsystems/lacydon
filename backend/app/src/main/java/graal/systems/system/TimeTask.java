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

import lombok.Data;

import java.time.Instant;

/**
 * Une attente (2026-10-19), sans pod : le moteur note l'étape en cours et la termine au premier tic
 * après l'échéance. Exactement UN des deux : {@code durationSeconds} (à compter du début de l'étape)
 * ou {@code until} (une date).
 */
@Data
public class TimeTask extends Task {
    private Integer durationSeconds;
    private Instant until;
}
