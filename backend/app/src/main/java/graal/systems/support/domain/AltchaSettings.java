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
 * Le défi ALTCHA de l'ouverture d'un ticket sans compte (SEC-8, 2026-10-06), à la place de Google
 * reCAPTCHA : preuve de travail auto-hébergée, aucun service tiers (souveraineté, P10).
 *
 * <ul>
 *   <li>{@code hmacKey} ← {@code GRAAL_ALTCHA_HMAC_KEY} (coffre : {@code ALTCHA_HMAC_KEY}) : signe chaque défi.
 *       Vide : la fonction est coupée (501 {@code feature_disabled}). Moins de 32 caractères :
 *       graal-api refuse de démarrer ;</li>
 *   <li>{@code maxNumber} : borne du nombre à retrouver (coût moyen du travail côté navigateur) ;</li>
 *   <li>{@code expires} : durée de validité d'un défi ; un défi n'est accepté qu'une fois.</li>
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
