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
import graal.systems.system.Device;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.core.*;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static graal.systems.system.api.Constants.DATA_DEVICE;
import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DeviceHandler {

    private final graal.systems.security.rbac.RbacService rbacService;
    private final DeviceManagerInputPort deviceManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    /**
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    public Mono<ServerResponse> findDevices(ServerRequest request) {
        Pageable pageRequest = PageUtils.getPageable(request);
        // Lot E4 : ?online=true|false, facultatif ; toute autre valeur = 400 nommé (pas un filtre muet).
        String rawOnline = request.queryParam("online").orElse(null);
        Boolean online = rawOnline == null || rawOnline.isBlank() ? null
                : "true".equalsIgnoreCase(rawOnline) ? Boolean.TRUE : "false".equalsIgnoreCase(rawOnline) ? Boolean.FALSE : null;
        boolean invalid = online == null && rawOnline != null && !rawOnline.isBlank();
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant -> invalid
                                ? Mono.<ServerResponse>error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("query parameter online must be true or false"))
                                : this.deviceManagerInputPort.findDevices(tenant, pageRequest, online)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_DEVICE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))));
    }

    public Mono<ServerResponse> findDeviceById(ServerRequest request) {
        String deviceId = request.pathVariable("device_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.deviceManagerInputPort.findDeviceById(tenant, deviceId)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_DEVICE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.DEVICE_NOT_FOUND.getError(deviceId))
                                        )));
    }

    public Mono<ServerResponse> createDevice(ServerRequest request) {
        Flux<Blob> parts = request.body(BodyExtractors.toParts())
                .ofType(FilePart.class)
                .map(part -> {
                    ByteBufferBlob blob = new ByteBufferBlob();
                    blob.setData(part.content());
                    BlobMetadata metadata = new BlobMetadata();
                    metadata.setFilename(part.headers().getContentDisposition().getFilename());
                    metadata.setSize(part.headers().getContentLength());
                    metadata.setContentType(part.headers().getContentType());
                    blob.setMetadata(metadata);
                    return blob;
                });
        return this.deviceManagerInputPort.createDevice(parts)
                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                        .contentType(Constants.DATA_DEVICE)
                        .bodyValue(m))
                ;
    }

    public Mono<ServerResponse> deleteDeviceById(ServerRequest request) {
        String deviceId = request.pathVariable("device_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.deviceManagerInputPort.deleteDeviceById(tenant, deviceId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.DEVICE_NOT_FOUND.getError(deviceId))
                                ));
    }

    private Device applyPatchToDevice(JsonPatch patch, Device targetDevice) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetDevice, Device.class);
    }

    /**
     * Le corps du PATCH, tel qu'il a été reçu. Pour une requête signée par l'appareil (ADR 0027),
     * il doit être EXACTEMENT celui dont l'empreinte a été signée ({@code X-Graal-Content-SHA256}) :
     * sans ce contrôle, une signature valide couvrirait n'importe quel patch — dont un
     * {@code target.kubeconfig} vers un autre cluster.
     */
    /** Le corps d'un PATCH signé est-il celui dont l'empreinte a été signée ? La raison du refus, sinon. */
    static java.util.Optional<String> signedBodyViolation(SignatureAuthenticationToken token, byte[] body) {
        if (!token.hasContentSha256()) {
            return java.util.Optional.of("header " + SignatureAuthenticationToken.CONTENT_SHA256_HEADER + " is required on a signed PATCH");
        }
        if (!token.matchesBody(body)) {
            return java.util.Optional.of("the body does not match " + SignatureAuthenticationToken.CONTENT_SHA256_HEADER);
        }
        return java.util.Optional.empty();
    }

    private Mono<JsonNode> patchBody(ServerRequest request) {
        return request.bodyToMono(byte[].class)
                .defaultIfEmpty(new byte[0])
                .flatMap(body -> ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .filter(SignatureAuthenticationToken.class::isInstance)
                        .map(SignatureAuthenticationToken.class::cast)
                        .flatMap(token -> signedBodyViolation(token, body)
                                .<Mono<byte[]>>map(reason -> Mono.error(StandardErrorCodes.SIGNATURE_REJECTED.wrapAsException(reason)))
                                .orElseGet(() -> Mono.just(body)))
                        .defaultIfEmpty(body))
                .map(body -> {
                    try {
                        return this.objectMapper.readTree(body);
                    } catch (tools.jackson.core.JacksonException e) {
                        // Le corps du CLIENT est illisible : 400 MALFORMED_BODY (MalformedBodyWebExceptionHandler), pas 500.
                        throw new org.springframework.core.codec.DecodingException("JSON decoding error", e);
                    }
                });
    }

    public Mono<ServerResponse> updateDevice(ServerRequest request) {
        String deviceId = request.pathVariable("device_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.deviceManagerInputPort.findDeviceById(tenant, deviceId)
                                        .flatMap(device ->
                                                patchBody(request)
                                                        .map(JsonUtils::toJsonPatch)
                                                        .flatMap(p ->
                                                                this.deviceManagerInputPort.updateDevice(tenant, device, applyPatchToDevice(p, device))
                                                                        .flatMap(e -> ServerResponse.ok()
                                                                                .contentType(DATA_DEVICE)
                                                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                                                .bodyValue(e))))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.DEVICE_NOT_FOUND.getError(deviceId))
                                        )));
    }
}
