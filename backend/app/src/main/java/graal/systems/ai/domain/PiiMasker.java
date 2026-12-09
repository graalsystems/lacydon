package graal.systems.ai.domain;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le masquage des données personnelles avant l'envoi au modèle (note 3.5 du registre) : des RÈGLES
 * françaises, chacune contrôlée par sa clé quand elle en a une, pour ne pas masquer un nombre qui ne
 * fait que leur ressembler.
 *
 * <ul>
 *   <li>IBAN : forme {@code CCkk BBBB…}, 15 à 34 caractères, clé ISO 7064 mod 97 = 1 ;</li>
 *   <li>NIR (numéro de sécurité sociale) : 15 chiffres (Corse {@code 2A}/{@code 2B}), clé
 *       {@code 97 - (n mod 97)} ;</li>
 *   <li>SIRET (14 chiffres) et SIREN (9 chiffres) : clé de Luhn ; un SIREN nu n'est masqué que groupé
 *       ({@code 123 456 789}) ou précédé du mot SIREN, sinon un nombre sur dix serait pris ;</li>
 *   <li>téléphone français : {@code 0X XX XX XX XX}, {@code +33 X…}, {@code 0033 X…} ;</li>
 *   <li>courriel.</li>
 * </ul>
 *
 * <p>Ce n'est pas un détecteur exhaustif : un nom propre ou une adresse postale passent. Le registre le
 * dit (Presidio en option, plus tard).</p>
 */
public final class PiiMasker {

    /** Le résultat : le texte masqué et le nombre de remplacements. */
    public record Masked(String text, int count) {
    }

    private static final Pattern IBAN = Pattern.compile("\\b[A-Z]{2}\\d{2}(?:[ ]?[A-Z0-9]{4}){2,7}(?:[ ]?[A-Z0-9]{1,3})?\\b");
    private static final Pattern NIR = Pattern.compile(
            "(?<![\\dA-Za-z])[12][ ]?\\d{2}[ ]?(?:0[1-9]|1[0-2]|[2-9]\\d)[ ]?(?:\\d{2}|2[ABab])[ ]?\\d{3}[ ]?\\d{3}[ ]?\\d{2}(?![\\dA-Za-z])");
    private static final Pattern SIRET = Pattern.compile("(?<!\\d)\\d{3}[ ]?\\d{3}[ ]?\\d{3}[ ]?\\d{5}(?!\\d)");
    private static final Pattern SIREN_GROUPED = Pattern.compile("(?<!\\d)\\d{3} \\d{3} \\d{3}(?!\\d)");
    private static final Pattern SIREN_NAMED = Pattern.compile("(?i)(siren\\s*(?:n[°o]\\s*)?[:#]?\\s*)(\\d{9})(?!\\d)");
    private static final Pattern PHONE = Pattern.compile("(?<![\\d+])(?:\\+33[ .-]?|0033[ .-]?|0)[1-9](?:[ .-]?\\d{2}){4}(?!\\d)");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    public static final String IBAN_TOKEN = "[IBAN]";
    public static final String NIR_TOKEN = "[NIR]";
    public static final String SIRET_TOKEN = "[SIRET]";
    public static final String SIREN_TOKEN = "[SIREN]";
    public static final String PHONE_TOKEN = "[TELEPHONE]";
    public static final String EMAIL_TOKEN = "[COURRIEL]";

    private PiiMasker() {
    }

    public static Masked mask(String text) {
        if (text == null || text.isEmpty()) {
            return new Masked(text, 0);
        }
        int[] count = {0};
        String out = replace(text, IBAN, m -> isIban(m.group()) ? IBAN_TOKEN : null, count);
        out = replace(out, NIR, m -> isNir(m.group()) ? NIR_TOKEN : null, count);
        out = replace(out, SIRET, m -> luhn(digits(m.group())) ? SIRET_TOKEN : null, count);
        out = replaceNamedSiren(out, count);
        out = replace(out, SIREN_GROUPED, m -> luhn(digits(m.group())) ? SIREN_TOKEN : null, count);
        out = replace(out, PHONE, m -> PHONE_TOKEN, count);
        out = replace(out, EMAIL, m -> EMAIL_TOKEN, count);
        return new Masked(out, count[0]);
    }

    private interface Rule {
        /** Le remplacement, ou {@code null} pour garder le texte tel quel (clé fausse). */
        String apply(Matcher matcher);
    }

    private static String replace(String text, Pattern pattern, Rule rule, int[] count) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder out = new StringBuilder();
        boolean any = false;
        while (matcher.find()) {
            String replacement = rule.apply(matcher);
            if (replacement == null) {
                continue;
            }
            any = true;
            count[0]++;
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        if (!any) {
            return text;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String replaceNamedSiren(String text, int[] count) {
        Matcher matcher = SIREN_NAMED.matcher(text);
        StringBuilder out = new StringBuilder();
        boolean any = false;
        while (matcher.find()) {
            if (!luhn(matcher.group(2))) {
                continue;
            }
            any = true;
            count[0]++;
            matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(1) + SIREN_TOKEN));
        }
        if (!any) {
            return text;
        }
        matcher.appendTail(out);
        return out.toString();
    }

    static String digits(String value) {
        return value.replaceAll("[^0-9]", "");
    }

    /** ISO 13616 : lettres → nombres, les quatre premiers caractères à la fin, reste de 97 = 1. */
    static boolean isIban(String candidate) {
        String iban = candidate.replace(" ", "").toUpperCase(Locale.ROOT);
        if (iban.length() < 15 || iban.length() > 34) {
            return false;
        }
        String rearranged = iban.substring(4) + iban.substring(0, 4);
        StringBuilder numeric = new StringBuilder();
        for (char c : rearranged.toCharArray()) {
            if (Character.isDigit(c)) {
                numeric.append(c);
            } else if (c >= 'A' && c <= 'Z') {
                numeric.append(c - 'A' + 10);
            } else {
                return false;
            }
        }
        return new BigInteger(numeric.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    /** NIR à 15 caractères : clé = 97 - (13 premiers mod 97), {@code 2A} → 19, {@code 2B} → 18. */
    static boolean isNir(String candidate) {
        String nir = candidate.replace(" ", "").toUpperCase(Locale.ROOT);
        if (nir.length() != 15) {
            return false;
        }
        String body = nir.substring(0, 13);
        String key = nir.substring(13);
        if (body.contains("2A")) {
            body = body.replace("2A", "19");
        } else if (body.contains("2B")) {
            body = body.replace("2B", "18");
        }
        if (!body.chars().allMatch(Character::isDigit) || !key.chars().allMatch(Character::isDigit)) {
            return false;
        }
        long n = Long.parseLong(body);
        return 97 - (n % 97) == Long.parseLong(key);
    }

    static boolean luhn(String number) {
        if (number.isEmpty() || !number.chars().allMatch(Character::isDigit)) {
            return false;
        }
        int sum = 0;
        boolean twice = false;
        for (int i = number.length() - 1; i >= 0; i--) {
            int d = number.charAt(i) - '0';
            if (twice) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }
}
