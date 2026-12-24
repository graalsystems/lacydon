package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.RangerImportInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/**
 * The Ranger import (ADR 0105, lot H9): {@link RangerTranslator} under the permission to write the project,
 * checked
 * BEFORE the body is read (like the Oozie import). Dry run only: the proposals are set through
 * {@code POST /assignments}, after review — an import never grants a permission automatically.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RangerImportManager implements RangerImportInputPort {

    private final RbacService rbacService;

    @Override
    public Mono<Map<String, Object>> importRanger(Tenant tenant, Project project, Mono<JsonNode> body) {
        return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT),
                Mono.defer(() -> body
                        .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .flatMap(export -> {
                            try {
                                return Mono.just(RangerTranslator.translate(export));
                            } catch (IllegalArgumentException e) {
                                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage()));
                            }
                        })));
    }
}
