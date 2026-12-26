package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.adapter.SqlEndpointAuthenticator.Caller;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** How long an accepted password is remembered (ADR 0139): never past the time its answer holds. */
class SqlEndpointGateTest {

    private Instant now = Instant.parse("2026-12-25T10:00:00Z");
    private Instant until = this.now.plus(Duration.ofHours(1));
    private boolean valid = true;
    private final AtomicInteger asked = new AtomicInteger();
    private final SqlEndpointGate gate = new SqlEndpointGate(password -> Mono.defer(() -> {
        this.asked.incrementAndGet();
        return this.valid ? Mono.just(new Caller(new Tenant(), "u1", null, this.until)) : Mono.empty();
    }), new SqlEndpointSettings(true, "sql.example.org", 10, 50, Duration.ofHours(1), Duration.ofMinutes(5), Duration.ofSeconds(30), 20),
            () -> this.now);

    private boolean accepted() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("a-token");
        return this.gate.authenticate(headers).blockOptional().isPresent();
    }

    @Test
    @DisplayName("half a minute, then the question is asked again")
    void remembered() {
        assertThat(accepted()).isTrue();
        this.now = this.now.plusSeconds(29);
        assertThat(accepted()).isTrue();
        assertThat(this.asked).hasValue(1);
        this.valid = false;
        this.now = this.now.plusSeconds(1);
        assertThat(accepted()).isFalse();
        assertThat(this.asked).hasValue(2);
    }

    @Test
    @DisplayName("less when the answer holds for less: a token about to expire, an account checked a while ago")
    void neverPastTheAnswer() {
        this.until = this.now.plusSeconds(10);
        assertThat(accepted()).isTrue();
        this.valid = false;
        this.now = this.now.plusSeconds(9);
        assertThat(accepted()).as("still what was answered").isTrue();
        this.now = this.now.plusSeconds(1);
        assertThat(accepted()).as("the token has expired").isFalse();
    }
}
