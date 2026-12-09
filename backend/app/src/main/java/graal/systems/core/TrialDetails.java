package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import javax.money.MonetaryAmount;
import java.time.Instant;

@Data
public class TrialDetails extends Details {
    private Instant expire;
    private MonetaryAmount amount;
    /**
     * Un essai SANS fin ni plafond (2026-11-06) : ni {@link #expire}, ni {@link #amount}, toujours valide. Posé et
     * retiré par l'administrateur de la PLATEFORME seul ({@code PaymentMethodManager}) ; {@code null} quand l'essai
     * est borné, pour que la ligne sérialisée d'un essai ordinaire reste octet pour octet celle d'avant.
     */
    private Boolean unlimited;

    /** Vrai pour un essai sans fin ni plafond (pas un accesseur de bean : Jackson ne le sérialise pas). */
    public boolean withoutLimit() {
        return Boolean.TRUE.equals(this.unlimited);
    }
}
