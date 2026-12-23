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
 * The kernel of a session (ADR 0042 §5): the {@code graal_kernel_server.py} server of the pod of the
 * {@code kernel} workspace, reached by graal-api ALONE (NetworkPolicy of the workspace) with the credential
 * derived
 * from the workspace. Kernel unreachable (pod not ready yet, stopped): {@code ServiceUnavailableException}
 * (503).
 */
public interface KernelAdapter {

    Mono<SessionResult> execute(Tenant tenant, Workspace workspace, String code, int timeoutSeconds);
}
