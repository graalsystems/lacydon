package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A setting that would weaken the endpoint stops the start (ADR 0139). */
class SqlEndpointSettingsTest {

    private static SqlEndpointSettings of(boolean enabled, String host, Duration cache) {
        return new SqlEndpointSettings(enabled, host, 10, 50, Duration.ofHours(1), Duration.ofMinutes(5), cache, 30);
    }

    @Test
    void refusesWhatWouldWeakenIt() {
        assertThatCode(() -> of(true, "sql.example.org", Duration.ofMinutes(1))).doesNotThrowAnyException();
        assertThatThrownBy(() -> of(true, "sql.example.org", Duration.ofSeconds(61))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> of(true, "", Duration.ofSeconds(30))).isInstanceOf(RuntimeException.class);
        assertThatCode(() -> of(false, "", Duration.ofSeconds(30))).doesNotThrowAnyException();
    }

    /** Engines may be tagged with anything: that must not stop a platform that does not use the endpoint. */
    @Test
    void readsTheVersionOfTheEnginesOnlyWhenItIsOn() {
        assertThatCode(() -> new SqlEndpointFilter(of(false, "", Duration.ofSeconds(30)), null, null, "latest"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> new SqlEndpointFilter(of(true, "sql.example.org", Duration.ofSeconds(30)), null, null, "v483"))
                .isInstanceOf(IllegalStateException.class);
    }
}
