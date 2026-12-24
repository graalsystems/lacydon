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
 * The model of an endpoint, for ITS {@code fetch-model} init (F7.4, ADR 0063):
 * {@code GET /serving/<tenant>/<endpoint>/model.zip}, OUTSIDE the {@code /api/v1} contract (like
 * {@code /mlflow}).
 *
 * <ul>
 *   <li>No graal token: the pod has none. The caller presents {@code X-Graal-Endpoint-Token}, the DERIVED
 *       credential ({@link EndpointKeys.Purpose#MODEL}) of THIS endpoint, compared in constant time. Wrong,
 *       absent, or unknown endpoint: 404, without saying which.</li>
 *   <li>The archive is that of the registry version the endpoint serves ({@code ModelManager.downloadModel},
 *       zip produced as a stream), read under the SYSTEM identity of the tenant: the user's permission on
 *       the model was checked when the endpoint was created.</li>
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
            log.warn("Endpoint model refused: identifier missing or wrong (tenant {}, endpoint {})", tenantId, endpointId);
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
