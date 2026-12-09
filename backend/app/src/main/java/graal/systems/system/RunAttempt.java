// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.Metadata;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Le contexte d'un run lancé par une étape de workflow (2026-10-10, registre F3.9) : son numéro de
 * tentative ({@value #ATTEMPT_ENV}) et le run de workflow qui l'a lancé ({@value #WORKFLOW_RUN_ENV}),
 * posés par {@code WorkflowEngine} dans les métadonnées du run. Comme {@link LogicalDate}, seule une
 * valeur de forme fermée est rendue : une métadonnée posée à la main ne peut rien injecter dans le
 * gabarit du pod.
 */
public final class RunAttempt {

    public static final String ATTEMPT_KEY = "graal.systems/attempt";
    public static final String WORKFLOW_RUN_KEY = "graal.systems/workflow-run";
    public static final String ATTEMPT_ENV = "GRAAL_ATTEMPT";
    public static final String WORKFLOW_RUN_ENV = "GRAAL_WORKFLOW_RUN";
    /** Les paramètres du run de workflow (lot L2, 2026-10-21) : un objet JSON {@code {"nom":"valeur"}}. */
    public static final String PARAMETERS_KEY = "graal.systems/workflow-parameters";
    public static final String PARAMETERS_ENV = "GRAAL_WORKFLOW_PARAMETERS";
    public static final int MAX_PARAMETERS = 8192;

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private RunAttempt() {
    }

    private static Object value(JobRun run, String key) {
        Metadata metadata = run == null ? null : run.getMetadata();
        return metadata == null || metadata.any() == null ? null : metadata.any().get(key);
    }

    /** La tentative (1 à 99), si le run en porte une. */
    public static Optional<Integer> attempt(JobRun run) {
        Object value = value(run, ATTEMPT_KEY);
        if (value == null) {
            return Optional.empty();
        }
        try {
            int attempt = Integer.parseInt(String.valueOf(value));
            return attempt >= 1 && attempt <= 99 ? Optional.of(attempt) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** L'identifiant du run de workflow, s'il a une forme d'identifiant. */
    public static Optional<String> workflowRun(JobRun run) {
        Object value = value(run, WORKFLOW_RUN_KEY);
        return value instanceof String text && ID.matcher(text).matches() ? Optional.of(text) : Optional.empty();
    }

    /** Les paramètres du run de workflow (objet JSON borné), que le gabarit cite ({@code ?json_string}). */
    public static Optional<String> parameters(JobRun run) {
        Object value = value(run, PARAMETERS_KEY);
        return value instanceof String text && text.startsWith("{") && text.length() <= MAX_PARAMETERS ? Optional.of(text) : Optional.empty();
    }
}
