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
 * ONE byte range requested by {@code Range: bytes=…} (RFC 9110 §14.1.2), in one of its three
 * forms: {@code bytes=a-b}, {@code bytes=a-} (to the end) and {@code bytes=-n} (the last {@code n}
 * bytes — this is how a Parquet reader reads the footer without knowing the size).
 *
 * <p>What is NOT a simple range is ignored ({@link #parse} returns empty) and the whole object is sent, as
 * 200: several ranges ({@code bytes=0-1,5-6}, which neither the console nor hyparquet request), another
 * unit, invalid syntax, {@code b < a}. This is what the RFC allows ("a server MAY ignore the
 * Range header field"); a 416 is reserved for a WELL-FORMED range outside the object.</p>
 *
 * @param first        first byte, {@code null} for a suffix range
 * @param last         last byte, inclusive, {@code null} for "to the end" or a suffix range
 * @param suffixLength number of trailing bytes requested, {@code null} except for {@code bytes=-n}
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

    /** The range of a {@code Range} header, or empty when it must be ignored (see the class). */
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

    /** Digits only (no sign, no space) and without overflow, otherwise {@code null}. */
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

    /** {@code bytes=-0}: well formed, but no object satisfies it (RFC 9110 §14.1.2). */
    public boolean isNeverSatisfiable() {
        return this.suffixLength != null && this.suffixLength == 0;
    }

    /** The normalized form of the header, as relayed to the storage ({@code GetObject.range}). */
    public String toHeader() {
        if (isSuffix()) {
            return UNIT + "-" + this.suffixLength;
        }
        return UNIT + this.first + "-" + (this.last == null ? "" : this.last);
    }

    /**
     * The effective range within an object of {@code size} bytes, or empty if it covers none
     * (→ 416). A last byte beyond the end is brought back to the end; a suffix range longer
     * than the object designates the whole of it. An empty object satisfies no range.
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
