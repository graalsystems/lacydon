package graal.systems.support;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Une erreur de la console rapportée par {@code POST /client-errors} (2026-10-19) : ce que la frontière
 * d'erreur et les {@code onError} globaux de React Query ont vu, et rien d'autre. Les champs sont ceux du
 * corps tels que reçus (chaînes, {@code null} si absents) ; le domaine les valide, les tronque et retire
 * toute query string avant de les journaliser.
 *
 * <p><strong>Jamais de donnée saisie par l'utilisateur</strong> : la console n'envoie ni valeur de
 * formulaire, ni corps de requête, ni URL complète — la route est un chemin, sans {@code ?} ni {@code #}.</p>
 *
 * @param kind      ce qui a levé l'erreur, borné ({@link Kind})
 * @param message   le message de l'erreur
 * @param stack     la pile JavaScript, facultative
 * @param route     le chemin de la console ({@code /energie-demo/jobs}), facultatif
 * @param userAgent l'agent utilisateur du navigateur, facultatif
 * @param traceId   la référence de corrélation de l'API ({@code X-Request-Id}) quand l'erreur en vient
 * @param release   la version de la console qui l'a vue
 */
public record ClientError(String kind, String message, String stack, String route, String userAgent,
                          String traceId, String release) {

    /** Les noms de champs acceptés dans le corps, et eux seuls. */
    public static final java.util.List<String> FIELDS =
            java.util.List.of("kind", "message", "stack", "route", "userAgent", "traceId", "release");

    /**
     * Ce qui a levé l'erreur côté console. Borné : c'est aussi l'étiquette {@code kind} du compteur
     * {@code graal.client.errors}, dont la cardinalité ne doit pas dépendre de l'appelant.
     */
    public enum Kind {
        /** frontière d'erreur : un rendu ou un chargement de route a levé */
        RENDER,
        /** {@code QueryCache.onError} : une lecture a échoué */
        QUERY,
        /** {@code MutationCache.onError} : une écriture a échoué */
        MUTATION,
        /** autre source */
        OTHER;

        public String wire() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Optional<Kind> fromWire(String value) {
            return Arrays.stream(values()).filter(k -> k.wire().equals(value)).findFirst();
        }
    }
}
