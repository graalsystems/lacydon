package graal.systems.support.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** SEC-8 / règle 10 (2026-10-06) : l'adresse transmise au vérificateur du défi d'un ticket est X-Real-IP. */
class TicketClientIpTest {

    private static ServerRequest request(MockServerHttpRequest.BaseBuilder<?> builder) {
        return ServerRequest.create(MockServerWebExchange.from(builder.build()), HandlerStrategies.withDefaults().messageReaders());
    }

    @Test
    @DisplayName("X-Real-IP fait foi ; X-Forwarded-For (fourni par l'appelant) est ignoré")
    void realIpWins() {
        assertThat(TicketHandler.getRootClientIP(request(MockServerHttpRequest.post("/api/v1/tickets")
                .header("X-Real-IP", "203.0.113.7").header("X-Forwarded-For", "198.51.100.1, 203.0.113.7")))).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("sans X-Real-IP : aucune adresse, jamais X-Forwarded-For[0]")
    void noRealIpNoAddress() {
        assertThat(TicketHandler.getRootClientIP(request(MockServerHttpRequest.post("/api/v1/tickets")
                .header("X-Forwarded-For", "198.51.100.1")))).isNull();
    }
}
