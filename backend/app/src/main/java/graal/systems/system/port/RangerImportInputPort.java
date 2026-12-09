package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Project;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** L'import Ranger (ADR 0105, lot H9) : des propositions d'affectations, jamais appliquées. */
public interface RangerImportInputPort {

    /** Droit d'écrire le projet vérifié AVANT la lecture du corps ; rien n'est écrit. */
    Mono<Map<String, Object>> importRanger(Tenant tenant, Project project, Mono<JsonNode> body);
}
