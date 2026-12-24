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

/** The Ranger import (ADR 0105, lot H9): assignment proposals, never applied. */
public interface RangerImportInputPort {

    /** Permission to write the project checked BEFORE reading the body; nothing is written. */
    Mono<Map<String, Object>> importRanger(Tenant tenant, Project project, Mono<JsonNode> body);
}
