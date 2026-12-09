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
 * Inscription sur invitation (D9, 2026-11-15). {@code invitationSecret} ← {@code GRAAL_SIGNUP_INVITATION_SECRET}
 * (coffre : {@code SIGNUP_INVITATION_SECRET}) signe les invitations. VIDE : l'inscription est FERMÉE pour tous
 * (défaut sûr) et l'émission répond 501. Moins de 32 caractères : graal-api refuse de démarrer.
 */
@Data
@Component
@ConfigurationProperties(prefix = "graal.support.signup")
public class SignupSettings {
    private String invitationSecret;
    /** Validité par défaut d'une invitation. */
    private Duration invitationValidity = Duration.ofDays(7);
    /** Plafond de validité qu'un administrateur peut demander. */
    private Duration invitationMaxValidity = Duration.ofDays(30);
}
