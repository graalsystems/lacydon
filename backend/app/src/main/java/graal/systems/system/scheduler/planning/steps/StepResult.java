// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import java.time.Duration;
import java.util.Map;

/** What a call of an external step decided (ADR 0102). */
public sealed interface StepResult {

    /** The step succeeded with these outputs. */
    record Done(Map<String, Object> outputs, String progress) implements StepResult {
    }

    /** The attempt failed ; retries may apply. */
    record Failed(String error, Map<String, Object> outputs) implements StepResult {
    }

    /** The step is skipped (sensor with soft_fail, approval with on_timeout skip). */
    record Skipped(String why, Map<String, Object> outputs) implements StepResult {
    }

    /** Not finished : save the state, show the progress, call {@code poll} again after {@code next} (null : never). */
    record Pending(Map<String, Object> state, String progress, Duration next) implements StepResult {
    }

    static Done done(Map<String, Object> outputs) {
        return new Done(outputs, null);
    }

    static Failed failed(String error) {
        return new Failed(error, null);
    }
}
