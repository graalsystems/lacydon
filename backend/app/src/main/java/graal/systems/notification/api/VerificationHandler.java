package graal.systems.notification.api;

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

import graal.systems.core.SharedErrorCodes;
import graal.systems.notification.VerificationType;
import graal.systems.notification.port.VerificationManagerInputPort;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Arrays;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class VerificationHandler {

    private final VerificationManagerInputPort verificationManagerInputPort;
    private final RbacService rbacService;

    public Mono<ServerResponse> createVerification(ServerRequest request) {
        return platformOnly().then(Mono.defer(() -> {
            VerificationType type = type(request);
            return this.verificationManagerInputPort.createVerification(type, required(request, "value"))
                    .then(ServerResponse.status(HttpStatus.CREATED)
                            .build());
        }));
    }

    public Mono<ServerResponse> verifyCode(ServerRequest request) {
        return platformOnly().then(Mono.defer(() -> {
            String code = required(request, "code");
            return this.verificationManagerInputPort.findVerificationByCode(type(request), required(request, "value"), code)
                    .flatMap(m -> ServerResponse.ok()
                            .bodyValue(Map.of("status", m)));
        }));
    }

    /**
     * The rule of {@code POST /messages}: these routes send a message to any address. Before anything else is looked at.
     */
    private Mono<Void> platformOnly() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty()
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/message/send")));
    }

    private static String required(ServerRequest request, String name) {
        return request.queryParam(name).orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException(name));
    }

    private static VerificationType type(ServerRequest request) {
        String type = required(request, "type");
        return Arrays.stream(VerificationType.values())
                .filter(known -> known.name().equalsIgnoreCase(type))
                .findFirst()
                .orElseThrow(() -> SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("type",
                        Arrays.toString(VerificationType.values()), type));
    }
}
