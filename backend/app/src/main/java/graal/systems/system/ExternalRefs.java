package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Optional;

/**
 * La <strong>référence externe</strong> d'un run : une chaîne LIBRE, posée par l'appelant au lancement
 * ({@code external_ref} de {@code POST /jobs/{jobId}/runs}) pour retrouver son run (identifiant de sa demande, d'un
 * élément de travail…). La plateforme ne l'interprète pas : elle la range, la rend avec le run, la filtre
 * ({@code ?external_ref=}) et l'écrit dans la ligne d'audit de la création. Jamais modifiée ensuite.
 *
 * <p>Bornée à {@value #MAX_LENGTH} caractères, sans caractère de contrôle (un saut de ligne dans un journal ou un
 * CSV fausse la lecture) ; l'espace est permis, la chaîne vide ne l'est pas. Ce n'est PAS un secret : elle est
 * lisible par tout lecteur du run et du journal d'audit.</p>
 */
public final class ExternalRefs {

    public static final int MAX_LENGTH = 256;

    private ExternalRefs() {
    }

    /** La référence si elle est valable, sinon 400 {@code EXTERNAL_REF_INVALID}. {@code null} reste {@code null}. */
    public static String check(String value) {
        if (value == null) {
            return null;
        }
        String problem = problem(value);
        if (problem != null) {
            throw StandardErrorCodes.EXTERNAL_REF_INVALID.wrapAsException(problem);
        }
        return value;
    }

    /** Le filtre {@code ?external_ref=} : absent ou vide = pas de filtre ; sinon les mêmes règles que l'écriture. */
    public static Optional<String> filter(Optional<String> queryParam) {
        return queryParam.filter(v -> !v.isEmpty()).map(ExternalRefs::check);
    }

    static String problem(String value) {
        if (value.isBlank()) {
            return "it must not be blank";
        }
        if (value.codePointCount(0, value.length()) > MAX_LENGTH) {
            return "it is limited to " + MAX_LENGTH + " characters";
        }
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            return "it must not contain control characters";
        }
        return null;
    }
}
