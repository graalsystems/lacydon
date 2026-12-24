package graal.systems.app.telemetry;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import static org.assertj.core.api.Assertions.assertThat;

/** The X-Request-Id header, without a tracer (the real tracer: RequestCorrelationContextTest). */
class RequestIdWebFilterTest {

    @Test
    @DisplayName("without a trace: the server's request identifier, as an attribute and a response header; never the caller's")
    void withoutATraceTheServerRequestId() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/projects")
                .header("X-Request-ID", "forge"));
        new RequestIdWebFilter().filter(exchange, e -> e.getResponse().setComplete()).block();

        String id = exchange.getRequest().getId();
        assertThat((String) exchange.getAttribute(RequestIdWebFilter.ATTRIBUTE)).isEqualTo(id);
        assertThat(exchange.getResponse().getHeaders().getFirst(RequestIdWebFilter.HEADER)).isEqualTo(id).isNotEqualTo("forge");
        assertThat(RequestIdWebFilter.requestId(exchange)).isEqualTo(id);
    }

    @Test
    @DisplayName("a zero or empty traceId is not a trace")
    void emptyTraceIds() {
        assertThat(RequestIdWebFilter.isTraceId("4bf92f3577b34da6a3ce929d0e0e4736")).isTrue();
        assertThat(RequestIdWebFilter.isTraceId("00000000000000000000000000000000")).isFalse();
        assertThat(RequestIdWebFilter.isTraceId("")).isFalse();
        assertThat(RequestIdWebFilter.isTraceId(null)).isFalse();
    }
}
