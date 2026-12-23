package graal.systems.system.api;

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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.core.Secret;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SecretHandler {

    private final SecretManagerInputPort secretManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findSecretById(ServerRequest request) {
        String secretId = request.pathVariable("secret_id");
        // SEC-10 (2026-10-06): "never read a value back". `GET /secrets/{id}?data`
        // (findSecretDataById) opened the sealed secret and returned it in clear text to anyone with /secret/read.
        // No caller (console, MCP, seed, pods: runs receive their secrets through the run Secret and
        // `unseal.properties`): reading the value is SHUT OFF, 501 feature_disabled, before any
        // database read. The value is REPLACED (PATCH replace /data), it is not read back.
        if (request.queryParams().containsKey("data")) {
            return this.tenantWebArgumentResolver.getTenant(request)
                    .then(Mono.error(new graal.systems.core.FeatureDisabledException("secret-value-read")));
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // ADR 0095: the value is never returned, so it is not opened — reading a secret does not
                        // depend on the tenant's external vault.
                        this.secretManagerInputPort.findSecretMetadataById(tenant, secretId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_SECRET)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SECRET_NOT_FOUND.getError(secretId))
                                ));
    }

    public Mono<ServerResponse> findSecrets(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.secretManagerInputPort.findSecrets(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_SECRET)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> createSecret(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(Secret.class)
                                .flatMap(secret -> this.secretManagerInputPort.createSecret(tenant, secret)) // TODO check base64
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_SECRET)
                                        .bodyValue(m)))
                ;
    }

    private Secret applyPatchToSecret(JsonPatch patch, Secret targetSecret) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetSecret, Secret.class);
    }

    public Mono<ServerResponse> updateSecret(ServerRequest request) {
        String secretId = request.pathVariable("secret_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        // ADR 0095: the current value stays in its stored form; a PATCH that does not replace it
                        // does not reopen it, and does not rewrite it into the external vault.
                        this.secretManagerInputPort.findSecretMetadataById(tenant, secretId)
                                .flatMap(secret ->
                                        request.bodyToMono(JsonNode.class)
                                                .flatMap(body -> {
                                                    // The value is write-only: `replace /data` (the console's rotation)
                                                    // failed with "no such path". It is split off the patch and applied
                                                    // afterwards; removing it makes no sense (NOT NULL column): explicit 400.
                                                    JsonUtils.WriteOnlyPatch split = JsonUtils.splitWriteOnly(body, "data");
                                                    if (split.removed()) {
                                                        return Mono.error(StandardErrorCodes.SECRET_INVALID.wrapAsException("its value can be replaced, not removed"));
                                                    }
                                                    Secret patched = applyPatchToSecret(JsonUtils.toJsonPatch(split.others()), secret);
                                                    split.value().ifPresent(patched::setData);
                                                    return this.secretManagerInputPort.updateSecret(tenant, secret, patched);
                                                })
                                                .flatMap(e -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_SECRET)
                                                        .bodyValue(e)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SECRET_NOT_FOUND.getError(secretId))
                                ));
    }

    public Mono<ServerResponse> deleteSecretById(ServerRequest request) {
        String secretId = request.pathVariable("secret_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.secretManagerInputPort.deleteSecretById(tenant, secretId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.SECRET_NOT_FOUND.getError(secretId))
                                ));
    }
}
