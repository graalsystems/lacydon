package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The byte range ACTUALLY served: {@code Content-Range: bytes first-last/total} of a 206 response
 * (RFC 9110 §14.4). It is also what an S3 storage returns to a bounded {@code GetObject}: it is read back
 * rather than recomputed, the object size comes with it.
 *
 * @param first first byte served
 * @param last  last byte served, inclusive
 * @param total size of the whole object
 */
public record ContentRange(long first, long last, long total) {

    private static final Pattern HEADER = Pattern.compile("^\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);

    public ContentRange {
        if (first < 0 || last < first || total <= last) {
            throw new IllegalArgumentException("inconsistent range: " + first + "-" + last + "/" + total);
        }
    }

    /** Number of bytes served: the {@code Content-Length} of the 206 response. */
    public long length() {
        return this.last - this.first + 1;
    }

    public String toHeader() {
        return "bytes " + this.first + "-" + this.last + "/" + this.total;
    }

    /** The {@code Content-Range} of a 416: the size only, so the client can readjust. */
    public static String unsatisfied(long total) {
        return "bytes */" + total;
    }

    /**
     * A received {@code Content-Range}, or empty if it is absent, non-numeric or inconsistent (an unknown
     * size, {@code bytes 0-9/*}, is treated as an absence: the whole object will be served).
     */
    public static Optional<ContentRange> parse(String header) {
        if (header == null) {
            return Optional.empty();
        }
        Matcher m = HEADER.matcher(header);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            long first = Long.parseLong(m.group(1));
            long last = Long.parseLong(m.group(2));
            long total = Long.parseLong(m.group(3));
            if (first < 0 || last < first || total <= last) {
                return Optional.empty();
            }
            return Optional.of(new ContentRange(first, last, total));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
