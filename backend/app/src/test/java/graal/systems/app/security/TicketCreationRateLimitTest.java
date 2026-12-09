package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-8 (2026-10-06) : {@code POST /api/v1/tickets} est public (demande de support sans compte) et n'avait
 * aucune limite de débit. Même mécanisme que {@code POST /devices} : {@code X-Real-IP}, jamais
 * {@code X-Forwarded-For}, plafond global, 429 avec {@code Retry-After}.
 */
class TicketCreationRateLimitTest {

    private final TicketCreationRateLimit limit = new TicketCreationRateLimit(2, 3);
    private final AtomicInteger reached = new AtomicInteger();
    private final WebFilterChain chain = exchange -> {
        this.reached.incrementAndGet();
        return Mono.empty();
    };

    private MockServerWebExchange call(MockServerHttpRequest.BaseBuilder<?> request) {
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        this.limit.filter(exchange, this.chain).block();
        return exchange;
    }

    private HttpStatus post(String realIp, String forwardedFor) {
        MockServerHttpRequest.BodyBuilder request = MockServerHttpRequest.post(TicketCreationRateLimit.PATH);
        if (realIp != null) {
            request.header("X-Real-IP", realIp);
        }
        if (forwardedFor != null) {
            request.header("X-Forwarded-For", forwardedFor);
        }
        MockServerWebExchange exchange = call(request);
        return exchange.getResponse().getStatusCode() == null ? HttpStatus.OK : HttpStatus.valueOf(exchange.getResponse().getStatusCode().value());
    }

    @Test
    @DisplayName("au-delà de N tickets par minute pour une même X-Real-IP : 429 avec Retry-After, le handler n'est pas appelé")
    void limitPerRealIp() {
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
        MockServerWebExchange third = call(MockServerHttpRequest.post(TicketCreationRateLimit.PATH).header("X-Real-IP", "203.0.113.7"));
        assertThat(third.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(third.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(this.reached).hasValue(2);
    }

    @Test
    @DisplayName("X-Forwarded-For ne change pas de compartiment ; le plafond global borne un balayage réparti")
    void forwardedForAndGlobalCap() {
        assertThat(post(null, "198.51.100.1")).isEqualTo(HttpStatus.OK);
        assertThat(post(null, "198.51.100.2")).isEqualTo(HttpStatus.OK);
        assertThat(post(null, "198.51.100.3")).as("même compartiment « non identifiée »").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(post("203.0.113.9", null)).as("3e admise au global").isEqualTo(HttpStatus.OK);
        assertThat(post("203.0.113.10", null)).as("plafond global de 3 atteint").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("les lectures et les autres routes ne sont pas comptées")
    void onlyThePublicPostIsCounted() {
        for (int i = 0; i < 5; i++) {
            call(MockServerHttpRequest.get(TicketCreationRateLimit.PATH).header("X-Real-IP", "203.0.113.7"));
            call(MockServerHttpRequest.post("/api/v1/tickets/abc").header("X-Real-IP", "203.0.113.7"));
        }
        assertThat(this.reached).hasValue(10);
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
    }
}
