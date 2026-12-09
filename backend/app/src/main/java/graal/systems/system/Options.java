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
     * Lot L1 (ADR 0083 §2, 2026-10-21) : les connexions du projet ({@code /projects/{id}/connections},
     * ADR 0071) dont ce job a besoin, par id. La NetworkPolicy du run n'ouvre que leurs destinations,
     * quel que soit le type de job. Absent : aucun egress propre au run.
     */
    private java.util.List<String> connections;
    /**
     * ADR 0109 (2026-11-05) : les connexions du projet LIÉES au job — le run en reçoit les éléments en variables
     * {@code <prefix>_*} ({@link ConnectionBindingRules}). Une liaison implique {@link #connections} : la connexion liée
     * ouvre la sortie réseau du run comme une connexion citée.
     */
    private java.util.List<ConnectionBinding> connectionBindings;
}
