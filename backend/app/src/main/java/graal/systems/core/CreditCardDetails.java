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
 * A card, as graal keeps it: <strong>never the CVC, never the full number</strong>
 * (PCI DSS). The payment provider holds the card; graal only keeps what is needed to display it.
 *
 * <p>The CVC no longer has a field: a received {@code cvc} is ignored when the JSON is read
 * ({@code CreditCardDetailsMixin}), it reaches neither memory nor the database. The number is masked
 * AS SOON AS it is assigned ({@link #setNumber}): whatever the path (request, database, bridge), the object only
 * carries the last four digits. Rows written before are purged by the changelogs
 * {@code billing-updates-0.1-carte} and {@code support-updates-0.2-carte}.</p>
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

    /** {@code **** **** **** 1234} — idempotent: an already masked number stays so. */
    public static String mask(String number) {
        if (number == null) {
            return null;
        }
        String digits = number.replaceAll("[^0-9]", "");
        return digits.length() < 4 ? "****" : "**** **** **** " + digits.substring(digits.length() - 4);
    }
}
