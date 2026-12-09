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

import java.util.List;

@Data
public class Notifications {
    private List<Notification> onStart;
    private List<Notification> onSuccess;
    private List<Notification> onFailure;
    /** Alertes de service (lot L5) : retard, lenteur, reprise — évaluées par {@code SlaMonitor}, pas par un événement de run. */
    private List<Notification> onAlert;
}
