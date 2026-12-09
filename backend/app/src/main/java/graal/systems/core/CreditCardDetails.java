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

import lombok.AccessLevel;
import lombok.Data;
import lombok.Setter;

/**
 * Une carte, telle que graal la garde : <strong>jamais de CVC, jamais le numéro complet</strong>
 * (PCI DSS). Le prestataire de paiement tient la carte ; graal n'en garde que de quoi l'afficher.
 *
 * <p>Le CVC n'a plus de champ : un {@code cvc} reçu est ignoré à la lecture du JSON
 * ({@code CreditCardDetailsMixin}), il n'atteint ni la mémoire ni la base. Le numéro est masqué
 * DÈS l'affectation ({@link #setNumber}) : quel que soit le chemin (requête, base, pont), l'objet ne
 * porte que les quatre derniers chiffres. Les lignes écrites avant sont purgées par les changelogs
 * {@code billing-updates-0.1-carte} et {@code support-updates-0.2-carte}.</p>
 */
@Data
public class CreditCardDetails extends Details {
    private String expirationMonth;
    private String expirationYear;
    @Setter(AccessLevel.NONE)
    private String number;

    public void setNumber(String number) {
        this.number = mask(number);
    }

    /** {@code **** **** **** 1234} — idempotent : un numéro déjà masqué le reste. */
    public static String mask(String number) {
        if (number == null) {
            return null;
        }
        String digits = number.replaceAll("[^0-9]", "");
        return digits.length() < 4 ? "****" : "**** **** **** " + digits.substring(digits.length() - 4);
    }
}
