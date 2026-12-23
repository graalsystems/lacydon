package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * The position of an activity in a timeline, read from newest to oldest ({@code time}
 * descending, then {@code id}): the next page starts strictly after it. Opaque to
 * the caller ({@code X-Cursor}, like the audit log): {@code base64url("v1|<microseconds>|<id>")}.
 *
 * <p>Microseconds since the epoch, not a text timestamp: the column is a
 * {@code timestamptz} (microsecond precision), the round trip is exact whatever the JVM time
 * zone.</p>
 */
public record TimelineCursor(long micros, String id) {

    private static final String VERSION = "v1";
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

    public static TimelineCursor of(Instant time, String id) {
        return new TimelineCursor(time.getEpochSecond() * 1_000_000L + time.getNano() / 1_000, id);
    }

    public Instant time() {
        return Instant.ofEpochSecond(Math.floorDiv(this.micros, 1_000_000L), Math.floorMod(this.micros, 1_000_000L) * 1_000L);
    }

    public String encode() {
        String raw = VERSION + "|" + this.micros + "|" + this.id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @throws IllegalArgumentException if the value is not a cursor returned by {@link #encode()}
     */
    public static TimelineCursor decode(String value) {
        String raw;
        try {
            raw = new String(Base64.getUrlDecoder().decode(value.trim()), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid cursor", e);
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 3 || !VERSION.equals(parts[0]) || !ID.matcher(parts[2]).matches()) {
            throw new IllegalArgumentException("invalid cursor");
        }
        try {
            return new TimelineCursor(Long.parseLong(parts[1]), parts[2]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid cursor", e);
        }
    }
}
