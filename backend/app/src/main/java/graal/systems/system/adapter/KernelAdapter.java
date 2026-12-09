package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.SessionResult;
import graal.systems.system.Workspace;
import reactor.core.publisher.Mono;

/**
 * Le noyau d'une session (ADR 0042 §5) : le serveur {@code graal_kernel_server.py} du pod de l'espace
 * {@code kernel}, joint par graal-api SEUL (NetworkPolicy de l'espace) avec l'identifiant dérivé de
 * l'espace. Noyau injoignable (pod pas encore prêt, arrêté) : {@code ServiceUnavailableException} (503).
 */
public interface KernelAdapter {

    Mono<SessionResult> execute(Tenant tenant, Workspace workspace, String code, int timeoutSeconds);
}
