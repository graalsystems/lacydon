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
    @DisplayName("at most 5 streams per user; a closed stream gives back its slot")
    void perUser() {
        LogStreamLimits limits = new LogStreamLimits();
        List<LogStreamLimits.Lease> leases = new ArrayList<>();
        for (int i = 0; i < LogStreamLimits.PER_USER; i++) {
            leases.add(limits.acquire("t", "alice").orElseThrow());
        }
        assertThat(limits.acquire("t", "alice")).isEmpty();
        assertThat(limits.acquire("t", "bob")).as("another user").isPresent();
        leases.getFirst().release();
        leases.getFirst().release();
        assertThat(limits.acquire("t", "alice")).as("returned only once, counted only once").isPresent();
        assertThat(limits.acquire("t", "alice")).isEmpty();
    }

    @Test
    @DisplayName("at most 50 streams per tenant")
    void perTenant() {
        LogStreamLimits limits = new LogStreamLimits();
        for (int i = 0; i < LogStreamLimits.PER_TENANT; i++) {
            assertThat(limits.acquire("t", "u" + i)).isPresent();
        }
        Optional<LogStreamLimits.Lease> over = limits.acquire("t", "last");
        assertThat(over).isEmpty();
        assertThat(limits.acquire("other", "last")).isPresent();
        assertThat(limits.open()).isEqualTo(LogStreamLimits.PER_TENANT + 1);
    }

    @Test
    @DisplayName("when the replica stops, the open streams end (the client resumes elsewhere)")
    void closeEndsOpenStreams() {
        LogStreamLimits limits = new LogStreamLimits();
        Flux<String> stream = Flux.<String>never().takeUntilOther(limits.closing());

        StepVerifier.create(stream)
                .expectSubscription()
                .expectNoEvent(Duration.ofMillis(50))
                .then(limits::close)
                .verifyComplete();
        StepVerifier.create(Flux.<String>never().takeUntilOther(limits.closing()))
                .as("a stream opened after the stop ends immediately")
                .verifyComplete();
    }
}
