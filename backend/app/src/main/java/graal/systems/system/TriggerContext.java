// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.Metadata;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The context of a run launched by a trigger (2026-10-10, F3.11): its id
 * ({@value #TRIGGER_ENV}) and the event that launched it ({@value #EVENT_ENV}, a JSON bounded to
 * {@value #MAX_EVENT} characters). Put in the run metadata by {@code TriggerManager}; only
 * a value of closed form is rendered into the template, which quotes it ({@code ?json_string}).
 */
public final class TriggerContext {

    public static final String TRIGGER_KEY = "graal.systems/trigger";
    public static final String EVENT_KEY = "graal.systems/trigger-event";
    public static final String TRIGGER_ENV = "GRAAL_TRIGGER";
    public static final String EVENT_ENV = "GRAAL_TRIGGER_EVENT";
    public static final int MAX_EVENT = 4096;

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private TriggerContext() {
    }

    private static Object value(JobRun run, String key) {
        Metadata metadata = run == null ? null : run.getMetadata();
        return metadata == null || metadata.any() == null ? null : metadata.any().get(key);
    }

    public static Optional<String> trigger(JobRun run) {
        Object value = value(run, TRIGGER_KEY);
        return value instanceof String text && ID.matcher(text).matches() ? Optional.of(text) : Optional.empty();
    }

    public static Optional<String> event(JobRun run) {
        Object value = value(run, EVENT_KEY);
        return value instanceof String text && text.length() <= MAX_EVENT ? Optional.of(text) : Optional.empty();
    }
}
