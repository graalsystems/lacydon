// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import static org.assertj.core.api.Assertions.assertThat;

class LogStreamLimitsTest {

    @Test
    @DisplayName("au plus 5 flux par utilisateur ; un flux fermé rend sa place")
    void perUser() {
        LogStreamLimits limits = new LogStreamLimits();
        List<LogStreamLimits.Lease> leases = new ArrayList<>();
        for (int i = 0; i < LogStreamLimits.PER_USER; i++) {
            leases.add(limits.acquire("t", "alice").orElseThrow());
        }
        assertThat(limits.acquire("t", "alice")).isEmpty();
        assertThat(limits.acquire("t", "bob")).as("un autre utilisateur").isPresent();
        leases.getFirst().release();
        leases.getFirst().release();
        assertThat(limits.acquire("t", "alice")).as("rendu une seule fois, compté une seule fois").isPresent();
        assertThat(limits.acquire("t", "alice")).isEmpty();
    }

    @Test
    @DisplayName("au plus 50 flux par locataire")
    void perTenant() {
        LogStreamLimits limits = new LogStreamLimits();
        for (int i = 0; i < LogStreamLimits.PER_TENANT; i++) {
            assertThat(limits.acquire("t", "u" + i)).isPresent();
        }
        Optional<LogStreamLimits.Lease> over = limits.acquire("t", "dernier");
        assertThat(over).isEmpty();
        assertThat(limits.acquire("autre", "dernier")).isPresent();
        assertThat(limits.open()).isEqualTo(LogStreamLimits.PER_TENANT + 1);
    }

    @Test
    @DisplayName("à l'arrêt de la réplique, les flux ouverts se terminent (le client reprend ailleurs)")
    void closeEndsOpenStreams() {
        LogStreamLimits limits = new LogStreamLimits();
        Flux<String> stream = Flux.<String>never().takeUntilOther(limits.closing());

        StepVerifier.create(stream)
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(50))
                .then(limits::close)
                .verifyComplete();
        StepVerifier.create(Flux.<String>never().takeUntilOther(limits.closing()))
                .as("un flux ouvert après l'arrêt se termine aussitôt")
                .verifyComplete();
    }
}
