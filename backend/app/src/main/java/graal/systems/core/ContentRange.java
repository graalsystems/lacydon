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
 * La plage d'octets EFFECTIVEMENT servie : {@code Content-Range: bytes first-last/total} d'une réponse 206
 * (RFC 9110 §14.4). C'est aussi ce que rend un stockage S3 à un {@code GetObject} borné : on le relit
 * plutôt que de le recalculer, la taille de l'objet vient avec.
 *
 * @param first premier octet servi
 * @param last  dernier octet servi, inclus
 * @param total taille de l'objet entier
 */
public record ContentRange(long first, long last, long total) {

    private static final Pattern HEADER = Pattern.compile("^\\s*bytes\\s+(\\d+)-(\\d+)/(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);

    public ContentRange {
        if (first < 0 || last < first || total <= last) {
            throw new IllegalArgumentException("plage incohérente : " + first + "-" + last + "/" + total);
        }
    }

    /** Nombre d'octets servis : le {@code Content-Length} de la réponse 206. */
    public long length() {
        return this.last - this.first + 1;
    }

    public String toHeader() {
        return "bytes " + this.first + "-" + this.last + "/" + this.total;
    }

    /** Le {@code Content-Range} d'un 416 : la taille seule, pour que le client se recale. */
    public static String unsatisfied(long total) {
        return "bytes */" + total;
    }

    /**
     * Un {@code Content-Range} reçu, ou vide s'il est absent, non numérique ou incohérent (une taille
     * inconnue, {@code bytes 0-9/*}, est traitée comme une absence : on servira l'objet entier).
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
