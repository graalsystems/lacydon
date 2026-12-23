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

/** SEC-8 / rule 10 (2026-10-06): the address passed to the verifier of a ticket's challenge is X-Real-IP. */
class TicketClientIpTest {

    private static ServerRequest request(MockServerHttpRequest.BaseBuilder<?> builder) {
        return ServerRequest.create(MockServerWebExchange.from(builder.build()), HandlerStrategies.withDefaults().messageReaders());
    }

    @Test
    @DisplayName("X-Real-IP is authoritative; X-Forwarded-For (provided by the caller) is ignored")
    void realIpWins() {
        assertThat(TicketHandler.getRootClientIP(request(MockServerHttpRequest.post("/api/v1/tickets")
                .header("X-Real-IP", "203.0.113.7").header("X-Forwarded-For", "198.51.100.1, 203.0.113.7")))).isEqualTo("203.0.113.7");
    }

    @Test
    @DisplayName("without X-Real-IP: no address, never X-Forwarded-For[0]")
    void noRealIpNoAddress() {
        assertThat(TicketHandler.getRootClientIP(request(MockServerHttpRequest.post("/api/v1/tickets")
                .header("X-Forwarded-For", "198.51.100.1")))).isNull();
    }
}
