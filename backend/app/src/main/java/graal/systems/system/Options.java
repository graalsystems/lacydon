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

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
public abstract class Options implements Serializable {
    private boolean gpu;
    private String dockerImage;
    private String instanceType;
    private Map<String, String> env = new HashMap<>();
    /**
     * Lot L1 (ADR 0083 §2, 2026-10-21): the project connections ({@code /projects/{id}/connections},
     * ADR 0071) that this job needs, by id. The run's NetworkPolicy only opens their destinations,
     * whatever the job type. Absent: no egress specific to the run.
     */
    private java.util.List<String> connections;
    /**
     * ADR 0109 (2026-11-05): the project connections BOUND to the job — the run receives their elements in variables
     * {@code <prefix>_*} ({@link ConnectionBindingRules}). A binding implies {@link #connections}: the bound connection
     * opens the run's network egress like a cited connection.
     */
    private java.util.List<ConnectionBinding> connectionBindings;
}
