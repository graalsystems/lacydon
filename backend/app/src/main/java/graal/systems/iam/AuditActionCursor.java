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
 * La position d'une ligne dans le journal, dans l'ordre de lecture ({@code created} decroissant,
 * puis {@code id} decroissant) : la page suivante commence strictement apres elle. Opaque pour
 * l'appelant ({@code X-Cursor}) : {@code base64url("v1|<created>|<id>")}.
 *
 * <p>La paire {@code (created, id)} et non un decalage : une ligne ajoutee pendant qu'on pagine ne
 * fait ni sauter ni repeter une ligne (le journal ne fait que grandir, par le haut).</p>
 *
 * <p>{@code created} est la valeur de la colonne TELLE QUE LA BASE L'ECRIT
 * ({@code YYYY-MM-DDTHH:MI:SS.US}, sans fuseau), pas un {@code Instant} decode : le codec des
 * {@code timestamp} ({@code GraalInstantCodec}) ecrit en UTC et relit dans le fuseau de la JVM, et
 * un curseur qui ferait l'aller-retour par lui se decalerait sur un poste qui n'est pas en UTC.</p>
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
     * @throws IllegalArgumentException si la valeur n'est pas un curseur rendu par {@link #encode()}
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
