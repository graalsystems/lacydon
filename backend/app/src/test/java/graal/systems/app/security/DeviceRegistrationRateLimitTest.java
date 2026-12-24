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
 * Security review of 2026-10-01, item 4: rate limit of the public route POST /api/v1/devices,
 * by X-Real-IP (rule 10), never by X-Forwarded-For.
 */
class DeviceRegistrationRateLimitTest {

    private final DeviceRegistrationRateLimit limit = new DeviceRegistrationRateLimit(3);
    private final AtomicInteger reached = new AtomicInteger();
    private final WebFilterChain chain = exchange -> {
        this.reached.incrementAndGet();
        return Mono.empty();
    };

    private HttpStatus post(String realIp, String forwardedFor) {
        MockServerHttpRequest.BodyBuilder request = MockServerHttpRequest.post("/api/v1/devices");
        if (realIp != null) {
            request.header("X-Real-IP", realIp);
        }
        if (forwardedFor != null) {
            request.header("X-Forwarded-For", forwardedFor);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        this.limit.filter(exchange, this.chain).block();
        return exchange.getResponse().getStatusCode() == null ? HttpStatus.OK : HttpStatus.valueOf(exchange.getResponse().getStatusCode().value());
    }

    @Test
    @DisplayName("beyond N attempts per minute for the same X-Real-IP: 429, the handler is not called; another address passes")
    void limitPerRealIp() {
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("203.0.113.7", null)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(this.reached).hasValue(3);
        assertThat(post("203.0.113.8", null)).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("X-Forwarded-For does not choose the bucket: without X-Real-IP, a single shared bucket")
    void forwardedForDoesNotRotateTheBucket() {
        assertThat(post(null, "198.51.100.1")).isEqualTo(HttpStatus.OK);
        assertThat(post(null, "198.51.100.2")).isEqualTo(HttpStatus.OK);
        assertThat(post(null, "198.51.100.3")).isEqualTo(HttpStatus.OK);
        assertThat(post(null, "198.51.100.4")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("the other routes are not counted")
    void otherRoutes() {
        for (int i = 0; i < 10; i++) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/devices/x").header("X-Real-IP", "203.0.113.9").build());
            this.limit.filter(exchange, this.chain).block();
            assertThat(exchange.getResponse().getStatusCode()).isNull();
        }
    }

    @Test
    @DisplayName("debt 40: an IPv6 is counted per /64 — changing address within one's /64 does not change bucket; another /64 passes")
    void ipv6CountsPerSlash64() {
        assertThat(post("2001:db8:1:2::1", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("2001:db8:1:2:aaaa::7", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("[2001:db8:1:2:ffff:ffff:ffff:ffff]", null)).isEqualTo(HttpStatus.OK);
        assertThat(post("2001:db8:1:2::42", null)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(post("2001:db8:1:3::1", null)).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("buckets: IPv4 as is, mapped IPv4 = the IPv4, unreadable value = unidentified (never DNS)")
    void buckets() {
        assertThat(DeviceRegistrationRateLimit.bucket("203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(DeviceRegistrationRateLimit.bucket("::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
        assertThat(DeviceRegistrationRateLimit.bucket("2001:db8:1:2:3:4:5:6")).isEqualTo("2001:db8:1:2:0:0:0:0/64");
        assertThat(DeviceRegistrationRateLimit.bucket("attacker.example.fr")).isEqualTo(DeviceRegistrationRateLimit.UNIDENTIFIED);
    }

    @Test
    @DisplayName("debt 40: global ceiling against a distributed sweep; an address beyond its share does not consume it")
    void globalCeiling() {
        DeviceRegistrationRateLimit limited = new DeviceRegistrationRateLimit(2, 5);
        java.util.function.Function<String, HttpStatus> send = ip -> {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/devices").header("X-Real-IP", ip).build());
            limited.filter(exchange, this.chain).block();
            return exchange.getResponse().getStatusCode() == null ? HttpStatus.OK : HttpStatus.valueOf(exchange.getResponse().getStatusCode().value());
        };
        for (int i = 0; i < 10; i++) {
            send.apply("198.51.100.1"); // 2 admitted, 8 refused by the bucket: only 2 count toward the global one
        }
        assertThat(send.apply("198.51.100.2")).isEqualTo(HttpStatus.OK);
        assertThat(send.apply("198.51.100.3")).isEqualTo(HttpStatus.OK);
        assertThat(send.apply("198.51.100.4")).isEqualTo(HttpStatus.OK);
        assertThat(send.apply("198.51.100.5")).as("6th admitted globally > ceiling of 5").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(this.reached).hasValue(5);
    }
}
