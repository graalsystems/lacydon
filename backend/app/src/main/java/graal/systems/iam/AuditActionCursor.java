package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * The position of a row in the log, in reading order ({@code created} descending,
 * then {@code id} descending): the next page starts strictly after it. Opaque to
 * the caller ({@code X-Cursor}): {@code base64url("v1|<created>|<id>")}.
 *
 * <p>The pair {@code (created, id)} and not an offset: a row added while paging neither
 * skips nor repeats a row (the log only grows, from the top).</p>
 *
 * <p>{@code created} is the value of the column AS THE DATABASE WRITES IT
 * ({@code YYYY-MM-DDTHH:MI:SS.US}, without time zone), not a decoded {@code Instant}: the codec of
 * {@code timestamp}s ({@code GraalInstantCodec}) writes in UTC and reads back in the JVM's time zone, and
 * a cursor that made the round trip through it would shift on a workstation that is not on UTC.</p>
 */
public record AuditActionCursor(String created, String id) {

    private static final String VERSION = "v1";
    private static final Pattern CREATED = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?$");
    private static final Pattern ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

    public String encode() {
        String raw = VERSION + "|" + this.created + "|" + this.id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * @throws IllegalArgumentException if the value is not a cursor returned by {@link #encode()}
     */
    public static AuditActionCursor decode(String value) {
        String raw;
        try {
            raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid cursor", e);
        }
        String[] parts = raw.split("\\|", -1);
        if (parts.length != 3 || !VERSION.equals(parts[0])
                || !CREATED.matcher(parts[1]).matches() || !ID.matcher(parts[2]).matches()) {
            throw new IllegalArgumentException("invalid cursor");
        }
        return new AuditActionCursor(parts[1], parts[2]);
    }
}
