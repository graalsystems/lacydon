package graal.systems.iam.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.MfaPolicy;
import graal.systems.iam.port.MfaPolicyManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** F8.8 (2026-10-11): {@code GET} and {@code PUT /mfa-policy}. */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MfaPolicyHandler {

    private final MfaPolicyManagerInputPort mfaPolicyManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findMfaPolicy(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(this.mfaPolicyManagerInputPort::findPolicy)
                .flatMap(policy -> ServerResponse.ok().contentType(Constants.DATA_MFA_POLICY).bodyValue(policy));
    }

    public Mono<ServerResponse> updateMfaPolicy(ServerRequest request) {
        // The permission first (the manager checks it before the shape): the body is only read afterwards.
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(MfaPolicy.class)
                        .defaultIfEmpty(new MfaPolicy(null, null, null))
                        .flatMap(policy -> this.mfaPolicyManagerInputPort.updatePolicy(tenant, policy)))
                .flatMap(policy -> ServerResponse.ok().contentType(Constants.DATA_MFA_POLICY).bodyValue(policy));
    }
}
