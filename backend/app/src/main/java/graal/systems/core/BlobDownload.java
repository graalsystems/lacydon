package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Ce que rend un téléchargement qui a pu recevoir une plage d'octets ({@link ByteRange}) : l'objet entier
 * (200), une partie (206) ou rien, la plage tombant hors de l'objet (416). Un objet ABSENT reste un
 * {@code Mono} vide, comme avant.
 *
 * <p>Le contenu d'une partie est le flux du stockage, déjà borné par lui ({@code GetObject} avec
 * {@code Range}) : rien n'est lu en mémoire, et rien de plus que la plage ne sort du stockage.</p>
 */
public sealed interface BlobDownload {

    /**
     * L'objet entier. {@code rangesAccepted} : le stockage sait servir une plage (en-tête
     * {@code Accept-Ranges: bytes}) ; faux pour un adaptateur qui ignore {@code Range} (Azure aujourd'hui).
     */
    record Whole(Blob blob, boolean rangesAccepted) implements BlobDownload {
    }

    /** Une partie de l'objet ; {@code blob.getMetadata().getSize()} reste la taille de l'objet ENTIER. */
    record Partial(Blob blob, ContentRange range) implements BlobDownload {
    }

    /** La plage ne recouvre aucun octet d'un objet de {@code size} octets. */
    record Unsatisfiable(long size) implements BlobDownload {
    }
}
