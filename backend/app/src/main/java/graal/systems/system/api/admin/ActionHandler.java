package graal.systems.system.api.admin;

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

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Action;
import graal.systems.system.port.ActionManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ActionHandler {

    private final ActionManagerInputPort actionManagerInputPort;
    private final RbacService rbacService;

    /**
     * {@code POST /actions} is a PLATFORM route (security review of 2026-11-25): the targeted tenant comes from
     * the body ({@code metadata.tenant}), and {@code clean-tenant} deletes Kubernetes objects. Before, any
     * authenticated token passed it. {@code isPlatformAdministrator()} only, like {@code /tenants}; the refusal
     * (403) is raised BEFORE reading the body and outside the 400 fallback below.
     */
    public Mono<ServerResponse> execute(ServerRequest request) {
        return this.rbacService.isPlatformAdministrator()
                .defaultIfEmpty(false)
                .flatMap(admin -> Boolean.TRUE.equals(admin) ? executeAsPlatform(request)
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/action/execute")));
    }

    private Mono<ServerResponse> executeAsPlatform(ServerRequest request) {
        return request.bodyToMono(Action.class)
                .flatMap(action -> this.actionManagerInputPort.execute(action))
                .flatMap(action -> ServerResponse
                        .status(HttpStatus.CREATED)
                        .contentType(Constants.DATA_ACTION)
                        .bodyValue(action))
                // Any error becomes 400, EXCEPT "feature switched off": an action that relies on
                // a disabled module (the Kubernetes scheduler for force-update-status, through
                // graal.system.kubernetes-scheduler.enabled=false) must answer 501
                // feature_disabled, not "invalid request" (rule 2; measured by
                // FeatureFlagsContractTest, app module, C7). Same guard as DataHandler.
                .onErrorResume(ex -> !(ex instanceof FeatureDisabledException), ex -> ServerResponse.badRequest().build());
    }
}

