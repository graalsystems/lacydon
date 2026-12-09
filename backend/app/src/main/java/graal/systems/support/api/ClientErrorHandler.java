package graal.systems.support.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.support.ClientError;
import graal.systems.support.StandardErrorCodes;
import graal.systems.support.port.ClientErrorInputPort;
import graal.systems.support.port.ClientErrorInputPort.Rejection;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.function.Function;

/**
 * {@code POST /api/v1/client-errors} ({@code reportClientError}, 2026-10-19) : la console rapporte ce que sa
 * frontière d'erreur et ses {@code onError} globaux ont vu. Authentifié comme le reste de {@code /api/v1}
 * (jeton + {@code X-Tenant}, chaîne de sécurité unique) ; aucune permission exigée : l'appelant ne parle que
 * de sa propre session.
 *
 * <p>Ordre des refus : 501 si la fonction est coupée, 429 au-delà du plafond par appelant (compté AVANT de
 * lire le corps), 413 au-delà de {@value #MAX_BODY_BYTES} octets ({@code Content-Length} annoncé ou corps
 * {@code chunked}), 400 si le corps n'est pas un objet JSON d'au plus sept champs connus, tous chaînes.
 * Sinon <strong>202</strong>, sans corps : le rapport est journalisé, rien n'est créé.</p>
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ClientErrorHandler {

    public static final int MAX_BODY_BYTES = 16 * 1024;
    static final int RETRY_AFTER_SECONDS = 60;

    private final ClientErrorInputPort clientErrorInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> reportClientError(ServerRequest request) {
        return caller().flatMap(caller -> this.clientErrorInputPort.admit(caller.tenantId(), caller.principalId())
                .flatMap(admitted -> admitted
                        ? read(request).flatMap(read -> read.error() != null
                                ? read.error()
                                : this.clientErrorInputPort.report(caller.tenantId(), caller.principalId(), read.report())
                                        .then(ServerResponse.accepted().build()))
                        : ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                                .header("Retry-After", String.valueOf(RETRY_AFTER_SECONDS))
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.CLIENT_ERROR_RATE_LIMITED.getError(String.valueOf(RETRY_AFTER_SECONDS)))));
    }

    record Caller(String tenantId, String principalId) {
    }

    /** Le corps lu : un rapport, ou la réponse de refus déjà décidée (413, 400). */
    private record Read(ClientError report, Mono<ServerResponse> error) {
    }

    /** L'appelant, lu dans le jeton vérifié par la chaîne de sécurité — jamais dans un en-tête qu'il poserait. */
    private static Mono<Caller> caller() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .map(InternalAuthentication.class::cast)
                .map(a -> new Caller(String.valueOf(a.getTenantId()), String.valueOf(AbstractRbacService.principalIdOf(a))))
                .defaultIfEmpty(new Caller("-", "-"));
    }

    private Mono<Read> read(ServerRequest request) {
        if (request.headers().contentLength().orElse(0L) > MAX_BODY_BYTES) {
            return Mono.just(tooLarge());
        }
        return DataBufferUtils.join(request.body(BodyExtractors.toDataBuffers()), MAX_BODY_BYTES)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .map(this::parse)
                .onErrorResume(DataBufferLimitException.class, e -> Mono.just(tooLarge()));
    }

    private Read tooLarge() {
        this.clientErrorInputPort.rejected(Rejection.TOO_LARGE);
        return new Read(null, ServerResponse.status(HttpStatus.CONTENT_TOO_LARGE)
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.CLIENT_ERROR_TOO_LARGE.getError(String.valueOf(MAX_BODY_BYTES))));
    }

    private Read invalid(String why) {
        this.clientErrorInputPort.rejected(Rejection.INVALID);
        return new Read(null, ServerResponse.status(HttpStatus.BAD_REQUEST)
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.CLIENT_ERROR_INVALID.getError(why)));
    }

    /** Un objet JSON plat d'au plus sept champs CONNUS, chacun chaîne ou {@code null}. */
    private Read parse(byte[] bytes) {
        JsonNode node;
        try {
            node = this.objectMapper.readTree(bytes);
        } catch (JacksonException e) {
            return invalid("body is not JSON");
        }
        if (node == null || !node.isObject()) {
            return invalid("body must be a JSON object");
        }
        if (node.size() > ClientError.FIELDS.size()) {
            return invalid("too many fields");
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (!ClientError.FIELDS.contains(field.getKey())) {
                return invalid("unknown field " + field.getKey().substring(0, Math.min(40, field.getKey().length())));
            }
            if (!field.getValue().isString() && !field.getValue().isNull()) {
                return invalid(field.getKey() + " must be a string");
            }
        }
        Function<String, String> text = name -> node.path(name).isString() ? node.path(name).asString() : null;
        return new Read(new ClientError(text.apply("kind"), text.apply("message"), text.apply("stack"), text.apply("route"),
                text.apply("userAgent"), text.apply("traceId"), text.apply("release")), null);
    }
}
