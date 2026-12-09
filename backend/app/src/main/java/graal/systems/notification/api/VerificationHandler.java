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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Locale;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class VerificationHandler {

    private final VerificationManagerInputPort verificationManagerInputPort;

    public Mono<ServerResponse> createVerification(ServerRequest request) {
        String type = request.queryParam("type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
        String value = request.queryParam("value").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("value"));
        return this.verificationManagerInputPort.createVerification(VerificationType.valueOf(type.toUpperCase(Locale.ROOT)), value)
                .then(ServerResponse.status(HttpStatus.CREATED)
                        .build());
    }

    public Mono<ServerResponse> verifyCode(ServerRequest request) {
        String code = request.queryParam("code").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("code"));
        String type = request.queryParam("type").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("type"));
        String value = request.queryParam("value").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("value"));
        return this.verificationManagerInputPort.findVerificationByCode(VerificationType.valueOf(type.toUpperCase(Locale.ROOT)), value, code)
                .flatMap(m -> ServerResponse.ok()
                        .bodyValue(Map.of("status", m)));
    }
}
