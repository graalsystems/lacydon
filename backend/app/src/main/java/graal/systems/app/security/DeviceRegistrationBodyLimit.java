package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code POST /api/v1/devices} stays PUBLIC — orchestrator decision, security review of
 * 2026-09-29, option (a).
 *
 * <p>A device enrolling itself has no token yet. The real check is the <strong>signature
 * of the enrollment</strong> ({@code DeviceManager#createDevice}): the certificate present in the
 * PKCS#12 must be signed by the platform key of the enrollment designated by its extensions
 * (tenant, enrollment), otherwise nothing is created. What the public route left open was
 * the cost: an anonymous caller could send a body of arbitrary size, read and parsed before any
 * verification. Hence this explicit limit: beyond
 * {@code graal.security.device-registration.max-body-bytes} (default 64 KiB — a device PKCS#12
 * store is a few), <strong>413</strong>, whether the body announces its size
 * ({@code Content-Length}) or arrives {@code chunked}.</p>
 *
 * <p><strong>Still to be done</strong>: a RATE limit on this route (number of attempts
 * per address, {@code X-Real-IP}). See {@code backend/CLAUDE.md}.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeviceRegistrationBodyLimit implements WebFilter {

    public static final String PATH = "/api/v1/devices";
    /** Edge enrollment (ADR 0085 §7): "same body and rate limit as POST /devices". */
    public static final java.util.Set<String> PATHS = java.util.Set.of(PATH, GraalSecurityConfig.EDGE_ENROLL);
    public static final long DEFAULT_MAX_BODY_BYTES = 64 * 1024;

    private final long maxBodyBytes;

    public DeviceRegistrationBodyLimit(
            @Value("${graal.security.device-registration.max-body-bytes:" + DEFAULT_MAX_BODY_BYTES + "}") long maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!HttpMethod.POST.equals(request.getMethod()) || !PATHS.contains(request.getPath().pathWithinApplication().value())) {
            return chain.filter(exchange);
        }
        long announced = request.getHeaders().getContentLength();
        if (announced > this.maxBodyBytes) {
            exchange.getResponse().setStatusCode(HttpStatus.CONTENT_TOO_LARGE);
            return exchange.getResponse().setComplete();
        }
        AtomicLong read = new AtomicLong();
        ServerHttpRequest bounded = new ServerHttpRequestDecorator(request) {
            @Override
            public Flux<DataBuffer> getBody() {
                return super.getBody().handle((buffer, sink) -> {
                    if (read.addAndGet(buffer.readableByteCount()) > DeviceRegistrationBodyLimit.this.maxBodyBytes) {
                        org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                        sink.error(new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE,
                                "device registration body exceeds " + DeviceRegistrationBodyLimit.this.maxBodyBytes + " bytes"));
                    } else {
                        sink.next(buffer);
                    }
                });
            }
        };
        return chain.filter(exchange.mutate().request(bounded).build());
    }
}
