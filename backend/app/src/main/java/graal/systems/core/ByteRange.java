package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Locale;
import java.util.Optional;

/**
 * UNE plage d'octets demandée par {@code Range: bytes=…} (RFC 9110 §14.1.2), sous l'une de ses trois
 * formes : {@code bytes=a-b}, {@code bytes=a-} (jusqu'à la fin) et {@code bytes=-n} (les {@code n}
 * derniers octets — c'est par là qu'un lecteur Parquet lit le pied de page sans connaître la taille).
 *
 * <p>Ce qui n'est PAS une plage simple est ignoré ({@link #parse} rend vide) et l'objet part entier, en
 * 200 : plusieurs plages ({@code bytes=0-1,5-6}, que ni la console ni hyparquet ne demandent), une autre
 * unité, une syntaxe invalide, {@code b < a}. C'est ce que la RFC autorise (« a server MAY ignore the
 * Range header field ») ; un 416 est réservé à une plage BIEN FORMÉE hors de l'objet.</p>
 *
 * @param first        premier octet, {@code null} pour une plage suffixe
 * @param last         dernier octet inclus, {@code null} pour « jusqu'à la fin » ou une plage suffixe
 * @param suffixLength nombre d'octets de fin demandés, {@code null} sauf pour {@code bytes=-n}
 */
public record ByteRange(Long first, Long last, Long suffixLength) {

    private static final String UNIT = "bytes=";

    public static ByteRange of(long first, long last) {
        return new ByteRange(first, last, null);
    }

    public static ByteRange from(long first) {
        return new ByteRange(first, null, null);
    }

    public static ByteRange suffix(long length) {
        return new ByteRange(null, null, length);
    }

    /** La plage d'un en-tête {@code Range}, ou vide quand il faut l'ignorer (voir la classe). */
    public static Optional<ByteRange> parse(String header) {
        if (header == null) {
            return Optional.empty();
        }
        String value = header.strip();
        if (value.length() <= UNIT.length() || !value.substring(0, UNIT.length()).toLowerCase(Locale.ROOT).equals(UNIT)) {
            return Optional.empty();
        }
        String spec = value.substring(UNIT.length()).strip();
        if (spec.indexOf(',') >= 0) {
            return Optional.empty();
        }
        int dash = spec.indexOf('-');
        if (dash < 0 || spec.indexOf('-', dash + 1) >= 0) {
            return Optional.empty();
        }
        String a = spec.substring(0, dash).strip();
        String b = spec.substring(dash + 1).strip();
        Long first = a.isEmpty() ? null : digits(a);
        Long last = b.isEmpty() ? null : digits(b);
        if ((!a.isEmpty() && first == null) || (!b.isEmpty() && last == null)) {
            return Optional.empty();
        }
        if (first == null) {
            return last == null ? Optional.empty() : Optional.of(suffix(last));
        }
        if (last != null && last < first) {
            return Optional.empty();
        }
        return Optional.of(new ByteRange(first, last, null));
    }

    /** Des chiffres seulement (ni signe, ni espace) et sans débordement, sinon {@code null}. */
    private static Long digits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return null;
            }
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public boolean isSuffix() {
        return this.suffixLength != null;
    }

    /** {@code bytes=-0} : bien formée, mais aucun objet ne la satisfait (RFC 9110 §14.1.2). */
    public boolean isNeverSatisfiable() {
        return this.suffixLength != null && this.suffixLength == 0;
    }

    /** La forme normalisée de l'en-tête, telle qu'on la relaie au stockage ({@code GetObject.range}). */
    public String toHeader() {
        if (isSuffix()) {
            return UNIT + "-" + this.suffixLength;
        }
        return UNIT + this.first + "-" + (this.last == null ? "" : this.last);
    }

    /**
     * La plage effective dans un objet de {@code size} octets, ou vide si elle n'en recouvre aucun
     * (→ 416). Un dernier octet au-delà de la fin est ramené à la fin ; une plage suffixe plus longue
     * que l'objet le désigne entier. Un objet vide ne satisfait aucune plage.
     */
    public Optional<ContentRange> resolve(long size) {
        if (size <= 0 || isNeverSatisfiable()) {
            return Optional.empty();
        }
        if (isSuffix()) {
            return Optional.of(new ContentRange(Math.max(0, size - this.suffixLength), size - 1, size));
        }
        if (this.first >= size) {
            return Optional.empty();
        }
        long end = this.last == null ? size - 1 : Math.min(this.last, size - 1);
        return Optional.of(new ContentRange(this.first, end, size));
    }
}
