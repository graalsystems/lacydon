package graal.systems.billing.api;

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

import graal.systems.billing.port.UsageManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class UsageHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final UsageManagerInputPort usageManagerInputPort;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;

    public Mono<ServerResponse> findUsages(ServerRequest request) {
        Instant from = Instants.param(request, "from").orElse(this.instantFactory.now().minus(365, ChronoUnit.DAYS));
        Instant to = Instants.param(request, "to").orElse(this.instantFactory.now());
        // S0 : `case null` dans un switch était une avant-première JDK 17. Le legacy traitait
        // « paramètre `for` absent » comme « dimension tenant » : c'est écrit ici, à la source.
        String dimension = request.queryParam("for").orElse("tenant");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                {
                    Mono<List<Usage>> usages = switch (dimension) {
                        case "project" -> this.usageManagerInputPort.findUsages(tenant, from, to
                                , Map.of("project_id", request.queryParam("project").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("project")))
                        ).collectList();
                        // Dette 19 : job et jobrun répondaient 500 (« Unexpected value »). Les usages d'un run
                        // portent job_id et run_id (EventManager) ; mêmes paramètres que /costs.
                        case "job" -> this.usageManagerInputPort.findUsages(tenant, from, to
                                , Map.of("job_id", request.queryParam("job").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("job")))
                        ).collectList();
                        case "jobrun" -> this.usageManagerInputPort.findUsages(tenant, from, to
                                , Map.of("job_id", request.queryParam("job").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("job")),
                                        "run_id", request.queryParam("jobrun").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("jobrun")))
                        ).collectList();
                        case "tenant" -> this.usageManagerInputPort.findUsages(tenant, from, to).collectList();
                        default -> Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("for", "one of tenant, project, job, jobrun", dimension));
                    };

                    return usages
                            .flatMap(m -> ServerResponse.ok()
                                    .contentType(Constants.DATA_USAGE)
                                    .bodyValue(m));
                });
    }

    /**
     * Balayage des écritures (2026-10-03) : tout utilisateur du locataire créait des lignes d'usage — de la
     * FACTURATION. Réservé à l'administrateur de la plateforme ; l'usage des runs est écrit en interne
     * (BillingBridges, sous InternalCall), pas par cette route.
     */
    public Mono<ServerResponse> create(ServerRequest request) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty()
                        : Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("/usage/create")))
                .then(this.tenantWebArgumentResolver.getTenant(request))
                .flatMap(tenant ->
                        {
                            return request.bodyToMono(Usage.class)
                                    .flatMap(usage -> this.usageManagerInputPort.createUsage(tenant, usage))
                                    .flatMap(m -> ServerResponse.created(request.uriBuilder().build())
                                            .contentType(Constants.DATA_USAGE)
                                            .bodyValue(m));
                        }
                );
    }
}
