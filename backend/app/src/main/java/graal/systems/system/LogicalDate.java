// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.Metadata;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * La date LOGIQUE d'un run (2026-10-06, `feat/planification-rattrapage`) : l'occurrence cron qu'il
 * traite, pas l'heure de son lancement. Posée par le planificateur (rattrapage) et par les backfills
 * dans les métadonnées du run, sous {@value #KEY} ; le conteneur principal la reçoit en
 * {@value #ENV} (ISO-8601, UTC), et les étapes d'un workflow héritent de celle du run de workflow.
 *
 * <p>Seule une valeur qui se relit comme un {@link Instant} est rendue : une métadonnée posée à la
 * main ne peut rien injecter dans le gabarit du pod.
 */
public final class LogicalDate {

    public static final String KEY = "graal.systems/logical-date";
    public static final String ENV = "GRAAL_LOGICAL_DATE";

    private LogicalDate() {
    }

    public static void set(Metadata metadata, Instant logicalDate) {
        metadata.set(KEY, logicalDate.toString());
    }

    public static Optional<String> of(Metadata metadata) {
        if (metadata == null || metadata.any() == null) {
            return Optional.empty();
        }
        Object value = metadata.any().get(KEY);
        if (!(value instanceof String text)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Instant.parse(text).toString());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    public static Optional<String> of(JobRun run) {
        return run == null ? Optional.empty() : of(run.getMetadata());
    }

    public static Optional<String> of(WorkflowRun run) {
        return run == null ? Optional.empty() : of(run.getMetadata());
    }
}
