package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Une écriture qui n'a touché aucune ligne — dette 29 de {@code backend/CLAUDE.md}.
 *
 * <p>Le domaine relit la ressource (le {@code find}) puis écrit ({@code update}/{@code delete}). Entre
 * les deux, la ligne peut avoir disparu (suppression concurrente), ou le {@code where} de l'écriture
 * être plus étroit que celui du {@code find} (locataire, ligne globale…). Avant, l'adaptateur chaînait
 * {@code .then()} et l'API répondait 200/202 pour une opération qui n'avait pas eu lieu.</p>
 *
 * <p>Désormais l'adaptateur COMPTE les lignes ({@code rowsUpdated()}) et, sur zéro, lève cette
 * exception avec l'erreur {@code *_NOT_FOUND} DÉJÀ rendue par le handler de la ressource quand le
 * {@code find} est vide. {@code RefusalStatus} la sort en <strong>404</strong> : exactement la réponse
 * que l'appelant aurait eue si la ligne avait disparu une milliseconde plus tôt. Aucun code, aucun
 * statut nouveau.</p>
 */
public class NothingWrittenException extends InternalException {

    public NothingWrittenException(Error error) {
        super(error);
    }

    /**
     * À brancher derrière {@code .fetch().rowsUpdated()} d'une écriture qui désigne UNE ressource :
     * vide si au moins une ligne a été écrite, sinon {@link NothingWrittenException} avec {@code absent}.
     */
    public static Function<Long, Mono<Void>> atLeastOne(Supplier<Error> absent) {
        return rows -> rows != null && rows > 0
                ? Mono.<Void>empty()
                : Mono.<Void>error(new NothingWrittenException(absent.get()));
    }

    /** Variante d'une mise à jour qui rend l'objet écrit : {@code written} si au moins une ligne, sinon l'erreur. */
    public static <T> Function<Long, Mono<T>> atLeastOne(T written, Supplier<Error> absent) {
        return rows -> rows != null && rows > 0
                ? Mono.just(written)
                : Mono.<T>error(new NothingWrittenException(absent.get()));
    }
}
