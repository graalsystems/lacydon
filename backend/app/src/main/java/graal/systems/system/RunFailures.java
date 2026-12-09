package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * La raison NOMMÉE de l'échec d'un run, lisible sur le run lui-même (#1048, 2026-12-09) : {@code metadata.failure} de
 * {@code GET /jobs/{id}/runs/{id}}, recopié par {@code EventManager} depuis l'événement {@code failed} qui finit le run
 * (métadonnée {@code reason} de l'événement, et son message). Avant, la raison ne vivait que dans la frise (Kerberos,
 * device) ou nulle part (délai du Job dépassé : « Oups... ») — un agent ne distinguait pas « coupé à la durée max »
 * d'un échec de son code.
 *
 * <p>Forme : {@code {"reason": "DEADLINE_EXCEEDED", "message": "…", "max_duration_seconds": 120}} ; {@code
 * max_duration_seconds} seulement pour {@link #DEADLINE_EXCEEDED}. Les raisons : {@link #DEADLINE_EXCEEDED}, les codes
 * Kerberos ({@link KerberosFailures#CODES}), ceux d'un device ({@code RUN_REJECTED}, {@code RUN_EXPIRED},
 * {@code DEVICE_REVOKED}). Absente : aucune raison nommée (le code du run a échoué, sortie non nulle…).</p>
 *
 * <p>Écrite par le seul serveur : ni posée à la création ni changée par un {@code PATCH} du run ({@code JobManager}).</p>
 */
public final class RunFailures {

    /** La clé, dans les métadonnées du run. */
    public static final String RUN_METADATA = "failure";
    /** La clé de la raison, dans les métadonnées de l'événement {@code failed} et dans {@link #RUN_METADATA}. */
    public static final String REASON = "reason";
    /** La durée maximale qui s'appliquait (secondes), dans l'événement et dans {@link #RUN_METADATA}. */
    public static final String MAX_DURATION_SECONDS = "max_duration_seconds";
    /**
     * Le run a été coupé à sa durée maximale : le {@code activeDeadlineSeconds} de son Job, soit le {@code timeout_seconds}
     * du job, soit, plus court, le {@code max_run_duration_seconds} de la politique de l'agent qui l'a lancé.
     */
    public static final String DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED";

    /** Borne du message recopié sur le run. */
    static final int MAX_MESSAGE = 1000;

    private RunFailures() {
    }

    /** Le message de l'événement {@code failed} d'un run coupé à sa durée maximale ({@code null} : durée non lue). */
    public static String deadlineMessage(Long maxDurationSeconds) {
        return "Run stopped: it reached its maximum duration"
                + (maxDurationSeconds == null ? "" : " of " + maxDurationSeconds + " s")
                + " (" + DEADLINE_EXCEEDED + "). The limit is the job timeout, or the max_run_duration_seconds of the"
                + " policy of the agent that launched it when shorter.";
    }

    /**
     * Recopie la raison nommée d'un événement {@code failed} dans les métadonnées du run ({@link #RUN_METADATA}) ; rien
     * si l'événement n'en porte pas. Visible pour {@code EventManager} et ses tests.
     */
    public static void copy(Event event, JobRun run) {
        if (event == null || run == null || !"failed".equalsIgnoreCase(event.getType()) || event.getMetadata() == null) {
            return;
        }
        Object reason = event.getMetadata().any().get(REASON);
        if (!(reason instanceof String code) || code.isBlank()) {
            return;
        }
        Map<String, Object> failure = new LinkedHashMap<>();
        failure.put(REASON, code);
        String message = event.getMessage();
        if (message != null && !message.isBlank()) {
            failure.put("message", message.length() > MAX_MESSAGE ? message.substring(0, MAX_MESSAGE) + "…" : message);
        }
        if (event.getMetadata().any().get(MAX_DURATION_SECONDS) instanceof Number n) {
            failure.put(MAX_DURATION_SECONDS, n.longValue());
        }
        if (run.getMetadata() == null) {
            run.setMetadata(new Metadata());
        }
        run.getMetadata().set(RUN_METADATA, failure);
    }
}
