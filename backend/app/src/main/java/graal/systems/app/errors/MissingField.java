package graal.systems.app.errors;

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
 * Un champ obligatoire absent du corps, reconnu à l'erreur qu'il provoque à l'écriture (2026-10-05) : sans
 * cela, il sortait en 500 {@code UNKNOWN} (NoServerErrorOnWritesTest : secrets, moyens de paiement, règles de
 * pare-feu, catalogue, infrastructures…). Deux formes, cherchées dans toute la chaîne des causes :
 * <ul>
 *   <li>R2DBC : {@code Value for parameter <x> must not be null. Use bindNull(...) instead.} — un {@code bind}
 *       sur une valeur absente ;</li>
 *   <li>PostgreSQL : {@code null value in column "<x>" ... violates not-null constraint} (SQLSTATE 23502).</li>
 * </ul>
 * Le nom rendu est celui de la colonne ou du paramètre, en {@code snake_case} comme le contrat. C'est un FILET :
 * il ne défait pas un effet de bord déjà produit avant l'écriture (un appel à Keycloak, à S3) ; une valeur que
 * le domaine aurait dû calculer et non l'appelant lui fournir serait mal attribuée — d'où le WARN avec la cause.
 */
final class MissingField {

    private static final Pattern BIND = Pattern.compile("Value for parameter (\\w+) must not be null");
    private static final Pattern NOT_NULL = Pattern.compile("null value in column \"(\\w+)\"");

    private MissingField() {
    }

    static Optional<String> of(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String message = t.getMessage();
            if (message == null) {
                continue;
            }
            Matcher bind = BIND.matcher(message);
            if (bind.find()) {
                return Optional.of(bind.group(1));
            }
            Matcher notNull = NOT_NULL.matcher(message);
            if (notNull.find()) {
                return Optional.of(notNull.group(1));
            }
        }
        return Optional.empty();
    }
}
