package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.port.AiTenantInputPort;
import graal.systems.core.Tenant;
import graal.systems.rest.TenantUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;

/** Le locataire de la requête ({@code X-Tenant}, déjà authentifié par la chaîne de sécurité). */
@Component
public class AiTenantResolver {

    private final AiTenantInputPort tenants;

    public AiTenantResolver(AiTenantInputPort tenants) {
        this.tenants = tenants;
    }

    public Mono<Tenant> tenant(ServerRequest request) {
        String id;
        try {
            id = TenantUtils.getTenantId(request, false, false);
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        return this.tenants.findTenantById(id)
                .switchIfEmpty(Mono.error(() -> AiException.notFound("TENANT_NOT_FOUND", "Tenant " + id + " doesn't exist")));
    }
}
