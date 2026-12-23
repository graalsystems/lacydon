// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.Metadata;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The context of a run launched by a workflow step (2026-10-10, registry F3.9): its attempt
 * number ({@value #ATTEMPT_ENV}) and the workflow run that launched it ({@value #WORKFLOW_RUN_ENV}),
 * set by {@code WorkflowEngine} in the run metadata. Like {@link LogicalDate}, only a
 * value of closed shape is rendered: metadata set by hand cannot inject anything into the
 * pod template.
 */
public final class RunAttempt {

    public static final String ATTEMPT_KEY = "graal.systems/attempt";
    public static final String WORKFLOW_RUN_KEY = "graal.systems/workflow-run";
    public static final String ATTEMPT_ENV = "GRAAL_ATTEMPT";
    public static final String WORKFLOW_RUN_ENV = "GRAAL_WORKFLOW_RUN";
    /** The parameters of the workflow run (lot L2, 2026-10-21): a JSON object {@code {"name":"value"}}. */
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

    /** The attempt (1 to 99), if the run carries one. */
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

    /** The identifier of the workflow run, if it has the shape of an identifier. */
    public static Optional<String> workflowRun(JobRun run) {
        Object value = value(run, WORKFLOW_RUN_KEY);
        return value instanceof String text && ID.matcher(text).matches() ? Optional.of(text) : Optional.empty();
    }

    /** The parameters of the workflow run (bounded JSON object), which the template quotes ({@code ?json_string}). */
    public static Optional<String> parameters(JobRun run) {
        Object value = value(run, PARAMETERS_KEY);
        return value instanceof String text && text.startsWith("{") && text.length() <= MAX_PARAMETERS ? Optional.of(text) : Optional.empty();
    }
}
