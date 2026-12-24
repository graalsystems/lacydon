package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.math.BigInteger;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The IBAN (ISO 13616): normalized form, check digits, mask. Shared by the manual payment
 * provider (billing, mandate signed in the console) and sign-up (support, mandate declared on the
 * subscription form), which must refuse exactly the same IBANs.
 */
public final class Iban {

    private static final Pattern IBAN = Pattern.compile("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$");

    private Iban() {
    }

    /** Without spaces, in capitals; {@code ""} for {@code null}. */
    public static String normalize(String iban) {
        return iban == null ? "" : iban.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
    }

    /** ISO 13616: first four characters moved to the end, letters to numbers (A = 10), remainder modulo 97 = 1. */
    public static boolean isValid(String iban) {
        if (iban == null || !IBAN.matcher(iban).matches()) {
            return false;
        }
        String rearranged = iban.substring(4) + iban.substring(0, 4);
        StringBuilder digits = new StringBuilder();
        for (char c : rearranged.toCharArray()) {
            digits.append(Character.isDigit(c) ? String.valueOf(c) : String.valueOf(c - 'A' + 10));
        }
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    /** {@code FR76********************0189}: country, check digits, and only the last four. A valid IBAN is expected. */
    public static String mask(String iban) {
        return iban.substring(0, 4) + "*".repeat(Math.max(0, iban.length() - 8)) + iban.substring(iban.length() - 4);
    }
}
