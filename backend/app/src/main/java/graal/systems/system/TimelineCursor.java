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
 * La position d'une activité dans une timeline, lue du plus récent au plus ancien ({@code time}
 * décroissant, puis {@code id}) : la page suivante commence strictement après elle. Opaque pour
 * l'appelant ({@code X-Cursor}, comme le journal d'audit) : {@code base64url("v1|<microsecondes>|<id>")}.
 *
 * <p>Des microsecondes depuis l'époque, pas un horodatage texte : la colonne est un
 * {@code timestamptz} (précision de la microseconde), l'aller-retour est exact quel que soit le fuseau
 * de la JVM.</p>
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
     * @throws IllegalArgumentException si la valeur n'est pas un curseur rendu par {@link #encode()}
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
