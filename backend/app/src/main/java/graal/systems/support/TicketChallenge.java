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
 * An ALTCHA challenge (v1 format, which the {@code altcha} widget reads as is): find {@code number} such
 * that {@code SHA-256(salt + number) = challenge}. {@code signature} = HMAC-SHA-256 of {@code challenge}
 * with the platform key: the server keeps nothing at issue time, it re-checks everything on return.
 * {@code salt} carries the expiry ({@code …?expires=<epoch seconds>}).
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
