package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.EndpointKeys;
import graal.systems.core.SystemAuthentications;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.ModelManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * Le modèle d'un endpoint, pour SON init {@code fetch-model} (F7.4, ADR 0063) :
 * {@code GET /serving/<locataire>/<endpoint>/model.zip}, HORS contrat {@code /api/v1} (comme {@code /mlflow}).
 *
 * <ul>
 *   <li>Pas de jeton graal : le pod n'en a pas. L'appelant présente {@code X-Graal-Endpoint-Token}, l'identifiant
 *       DÉRIVÉ ({@link EndpointKeys.Purpose#MODEL}) de CET endpoint, comparé en temps constant. Faux, absent, ou
 *       endpoint inconnu : 404, sans dire lequel.</li>
 *   <li>L'archive est celle de la version du registre que sert l'endpoint ({@code ModelManager.downloadModel},
 *       zip produit en flux), lue sous l'identité SYSTÈME du locataire : le droit de l'utilisateur sur le modèle
 *       a été vérifié à la création de l'endpoint.</li>
 * </ul>
 */
@Slf4j
@Component
public class ServingModelHandler {

    public static final String TOKEN_HEADER = "X-Graal-Endpoint-Token";

    private final EndpointKeys endpointKeys;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final EndpointRepositoryAdapter endpointRepositoryAdapter;
    private final ModelManagerInputPort modelManagerInputPort;
    private final String issuers;

    @Autowired
    public ServingModelHandler(EndpointKeys endpointKeys, TenantRegistryAdapter tenantRegistryAdapter,
                               EndpointRepositoryAdapter endpointRepositoryAdapter, ModelManagerInputPort modelManagerInputPort,
                               @Value("${keycloak.issuers:}") String issuers) {
        this.endpointKeys = endpointKeys;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.endpointRepositoryAdapter = endpointRepositoryAdapter;
        this.modelManagerInputPort = modelManagerInputPort;
        this.issuers = issuers;
    }

    public Mono<ServerResponse> downloadModel(ServerRequest request) {
        String tenantId = request.pathVariable("tenant");
        String endpointId = request.pathVariable("endpoint");
        String token = request.headers().firstHeader(TOKEN_HEADER);
        Mono<ServerResponse> notFound = ServerResponse.status(HttpStatus.NOT_FOUND).build();
        if (!this.endpointKeys.matches(EndpointKeys.Purpose.MODEL, tenantId, endpointId, token)) {
            log.warn("Modèle d'endpoint refusé : identifiant absent ou faux (locataire {}, endpoint {})", tenantId, endpointId);
            return notFound;
        }
        return this.tenantRegistryAdapter.findTenantById(tenantId)
                .flatMap(tenant -> this.endpointRepositoryAdapter.findEndpointById(tenant, endpointId)
                        .filter(endpoint -> endpoint.getModelId() != null && endpoint.getModelVersion() != null)
                        .flatMap(endpoint -> SystemAuthentications.runAsSystem(
                                this.modelManagerInputPort.downloadModel(tenant, endpoint.getModelId(), endpoint.getModelVersion()),
                                tenantId, this.issuers)))
                .flatMap(blob -> ServerResponse.ok()
                        .contentType(MediaType.parseMediaType("application/zip"))
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .body(BodyInserters.fromDataBuffers(blob.toDataBuffer())))
                .switchIfEmpty(notFound);
    }
}
