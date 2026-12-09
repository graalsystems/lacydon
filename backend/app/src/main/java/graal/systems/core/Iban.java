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
 * L'IBAN (ISO 13616) : forme normalisée, clé de contrôle, masque. Partagé par le fournisseur de paiement
 * manuel (billing, mandat signé dans la console) et l'inscription (support, mandat déclaré sur le
 * formulaire d'abonnement), qui doivent refuser exactement les mêmes IBAN.
 */
public final class Iban {

    private static final Pattern IBAN = Pattern.compile("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$");

    private Iban() {
    }

    /** Sans espaces, en capitales ; {@code ""} pour {@code null}. */
    public static String normalize(String iban) {
        return iban == null ? "" : iban.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
    }

    /** ISO 13616 : quatre premiers caractères en fin, lettres en nombres (A = 10), reste modulo 97 = 1. */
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

    /** {@code FR76********************0189} : pays, clé, et les quatre derniers seulement. IBAN valide attendu. */
    public static String mask(String iban) {
        return iban.substring(0, 4) + "*".repeat(Math.max(0, iban.length() - 8)) + iban.substring(iban.length() - 4);
    }
}
