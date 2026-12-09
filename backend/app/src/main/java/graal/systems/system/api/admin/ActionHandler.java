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
     * {@code POST /actions} est une route de la PLATEFORME (revue sécurité du 2026-11-25) : le locataire visé vient du
     * corps ({@code metadata.tenant}), et {@code clean-tenant} supprime des objets Kubernetes. Avant, tout jeton
     * authentifié la passait. {@code isPlatformAdministrator()} seul, comme {@code /tenants} ; le refus (403) est
     * levé AVANT de lire le corps et hors du repli en 400 ci-dessous.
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
                // Toute erreur devient 400, SAUF « fonction coupee » : une action qui s'appuie sur
                // un module desactive (l'ordonnanceur Kubernetes pour force-update-status, par
                // graal.system.kubernetes-scheduler.enabled=false) doit repondre 501
                // feature_disabled, pas « requete invalide » (regle 2 ; mesure par
                // FeatureFlagsContractTest, module app, C7). Meme garde que DataHandler.
                .onErrorResume(ex -> !(ex instanceof FeatureDisabledException), ex -> ServerResponse.badRequest().build());
    }
}

