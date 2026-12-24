package graal.systems.support.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2026 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Invitation-only signup (D9, 2026-11-15). {@code invitationSecret} ← {@code GRAAL_SIGNUP_INVITATION_SECRET}
 * (vault: {@code SIGNUP_INVITATION_SECRET}) signs the invitations. EMPTY: signup is CLOSED to everyone
 * (safe default) and issuance answers 501. Fewer than 32 characters: graal-api refuses to start.
 */
@Data
@Component
@ConfigurationProperties(prefix = "graal.support.signup")
public class SignupSettings {
    private String invitationSecret;
    /** Default validity of an invitation. */
    private Duration invitationValidity = Duration.ofDays(7);
    /** Validity cap that an administrator can request. */
    private Duration invitationMaxValidity = Duration.ofDays(30);
}
