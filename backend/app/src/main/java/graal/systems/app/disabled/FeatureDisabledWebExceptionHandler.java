package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.web.WebProperties;
import org.springframework.boot.webflux.autoconfigure.error.AbstractErrorWebExceptionHandler;
import org.springframework.boot.webflux.error.ErrorAttributes;
import org.springframework.context.ApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/**
 * Translates {@link FeatureDisabledException} into <strong>501 {@code feature_disabled}</strong>.
 *
 * <p>Order {@code -3}, hence ahead of {@code InternalErrorWebExceptionHandler} (app.errors, single since
 * 2026-10-02) (order {@code -2}). Any error that is NOT a switched-off feature is returned as is by
 * {@code Mono.error(...)}: Spring then moves to the next handler of the chain. It is the same
 * mechanism as the one used to let {@code ResponseStatusException} through.</p>
 */
@Slf4j
@Component
@Order(-3)
public class FeatureDisabledWebExceptionHandler extends AbstractErrorWebExceptionHandler {

    public FeatureDisabledWebExceptionHandler(ErrorAttributes errorAttributes,
                                              WebProperties webProperties,
                                              ApplicationContext applicationContext,
                                              ServerCodecConfigurer serverCodecConfigurer) {
        super(errorAttributes, webProperties.getResources(), applicationContext);
        super.setMessageWriters(serverCodecConfigurer.getWriters());
        super.setMessageReaders(serverCodecConfigurer.getReaders());
    }

    @Override
    protected RouterFunction<ServerResponse> getRoutingFunction(ErrorAttributes errorAttributes) {
        return RouterFunctions.route(RequestPredicates.all(), this::render);
    }

    private Mono<ServerResponse> render(ServerRequest request) {
        Throwable error = getError(request);
        if (error instanceof FeatureDisabledException disabled) {
            log.info("501 feature_disabled on {}: {}", request.path(), disabled.getFeature());
            return ServerResponse.status(HttpStatus.NOT_IMPLEMENTED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(disabled.getError());
        }
        // Not for us: we hand over to the next handler (order -2).
        return Mono.error(error);
    }
}
