package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Un défi ALTCHA (format v1, que le widget {@code altcha} lit tel quel) : retrouver {@code number} tel
 * que {@code SHA-256(salt + number) = challenge}. {@code signature} = HMAC-SHA-256 de {@code challenge}
 * par la clé de la plateforme : le serveur ne garde rien à l'émission, il revérifie tout au retour.
 * {@code salt} porte l'échéance ({@code …?expires=<secondes epoch>}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonPropertyOrder({"algorithm", "challenge", "maxnumber", "salt", "signature"})
public class TicketChallenge {
    private String algorithm;
    private String challenge;
    private long maxnumber;
    private String salt;
    private String signature;
}
