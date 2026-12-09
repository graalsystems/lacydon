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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * L'en-tête {@code Idempotency-Key} des créations ({@code POST /jobs/{jobId}/runs}, {@code POST
 * /projects/{projectId}/jobs}) : ses bornes, sa durée de conservation, l'empreinte de ce qu'il désigne.
 *
 * <p>Contrat : la clé est choisie par l'appelant (un UUID, ou un identifiant de sa demande) ; elle est
 * <strong>réservée</strong> pour (locataire, appelant, opération). Un rejeu avec la même clé et la même cible rend
 * la ressource déjà créée ({@code 200}, en-tête {@value #REPLAYED_HEADER}) au lieu d'en créer une seconde ; la même
 * clé pour une AUTRE cible est refusée (409 {@code IDEMPOTENCY_KEY_REUSED}) ; un rejeu pendant que la première
 * requête s'exécute encore répond 409 {@code IDEMPOTENCY_KEY_IN_PROGRESS} avec {@code Retry-After}. Conservée
 * {@link #RETENTION} ; au-delà, la clé n'existe plus et désigne une création neuve.</p>
 */
public final class IdempotencyKeys {

    public static final String HEADER = "Idempotency-Key";
    /** Posé à {@code true} sur la réponse d'un rejeu : la ressource rendue n'a pas été créée par CETTE requête. */
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";
    /** Combien de temps une clé reste réservée. Documenté au contrat ({@code Idempotency-Key}). */
    public static final Duration RETENTION = Duration.ofHours(24);
    public static final int MAX_LENGTH = 255;

    /** ASCII imprimable sans espace : une clé se recopie dans un journal, une URL, un tableur. */
    private static final Pattern VALID = Pattern.compile("^[\\x21-\\x7E]{1," + MAX_LENGTH + "}$");

    private IdempotencyKeys() {
    }

    /**
     * La clé de la requête : vide si l'en-tête est absent ; 400 {@code INVALID_IDEMPOTENCY_KEY} s'il est répété, vide,
     * trop long ou hors de l'ASCII imprimable.
     */
    public static Optional<String> parse(List<String> headerValues) {
        if (headerValues == null || headerValues.isEmpty()) {
            return Optional.empty();
        }
        if (headerValues.size() > 1) {
            throw StandardErrorCodes.INVALID_IDEMPOTENCY_KEY.wrapAsException("the header must appear once");
        }
        String value = headerValues.getFirst() == null ? "" : headerValues.getFirst().trim();
        if (!VALID.matcher(value).matches()) {
            throw StandardErrorCodes.INVALID_IDEMPOTENCY_KEY.wrapAsException(
                    "1 to " + MAX_LENGTH + " printable ASCII characters, without space");
        }
        return Optional.of(value);
    }

    /** Empreinte SHA-256 (hex) des parties, séparées sans ambiguïté : ce que la clé désigne. */
    public static String fingerprint(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] bytes = (part == null ? "" : part).getBytes(StandardCharsets.UTF_8);
                digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) ':');
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
