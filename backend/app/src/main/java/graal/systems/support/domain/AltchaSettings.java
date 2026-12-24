package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The ALTCHA challenge for opening a ticket without an account (SEC-8, 2026-10-06), in place of Google
 * reCAPTCHA: self-hosted proof of work, no third-party service (sovereignty, P10).
 *
 * <ul>
 *   <li>{@code hmacKey} ← {@code GRAAL_ALTCHA_HMAC_KEY} (vault: {@code ALTCHA_HMAC_KEY}): signs each challenge.
 *       Empty: the feature is off (501 {@code feature_disabled}). Fewer than 32 characters:
 *       graal-api refuses to start;</li>
 *   <li>{@code maxNumber}: bound of the number to find (average cost of the work on the browser side);</li>
 *   <li>{@code expires}: validity period of a challenge; a challenge is only accepted once.</li>
 * </ul>
 */
@Data
@Component
@ConfigurationProperties(prefix = "graal.support.altcha")
public class AltchaSettings {
    private String hmacKey;
    private long maxNumber = 100_000;
    private Duration expires = Duration.ofMinutes(10);
}
