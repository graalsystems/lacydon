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
 * {@code POST /api/v1/devices} reste PUBLIC — decision de l'orchestrateur, revue securite du
 * 2026-09-29, option (a).
 *
 * <p>Un appareil qui s'enrole n'a pas encore de jeton. Le vrai controle est la <strong>signature
 * de l'enrolement</strong> ({@code DeviceManager#createDevice}) : le certificat present dans le
 * PKCS#12 doit etre signe par la cle de plateforme de l'enrolement que designent ses extensions
 * (locataire, enrolement), sinon rien n'est cree. Ce que la route publique laissait ouvert, c'est
 * le cout : un anonyme pouvait envoyer un corps de taille arbitraire, lu et parse avant toute
 * verification. D'ou cette borne, explicite : au-dela de
 * {@code graal.security.device-registration.max-body-bytes} (defaut 64 Kio — un magasin PKCS#12
 * d'appareil en fait quelques-uns), <strong>413</strong>, que le corps annonce sa taille
 * ({@code Content-Length}) ou qu'il arrive en {@code chunked}.</p>
 *
 * <p><strong>Reste a faire</strong> : une limite de DEBIT sur cette route (nombre de tentatives
 * par adresse, {@code X-Real-IP}). Voir {@code backend/CLAUDE.md}.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class DeviceRegistrationBodyLimit implements WebFilter {

    public static final String PATH = "/api/v1/devices";
    /** L'enrôlement edge (ADR 0085 §7) : « même borne de corps et de débit que POST /devices ». */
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
