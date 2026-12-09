// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.Task;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Executes one type of step that graal-api runs itself, without a pod (ADR 0102). {@link #start} is called once per
 * attempt ; when it answers {@link StepResult.Pending}, {@link #poll} is called again at the asked time, with the state
 * it saved. A call is bounded by {@link #callTimeout}.
 */
public interface StepExecutor {

    boolean supports(Task task);

    Mono<StepResult> start(StepCall call);

    default Mono<StepResult> poll(StepCall call) {
        return start(call);
    }

    /** The longest a single call may take (the lease is a little longer). */
    default Duration callTimeout(Task task) {
        int seconds = task.getTimeoutSeconds() == null ? 120 : Math.min(task.getTimeoutSeconds(), 900);
        return Duration.ofSeconds(Math.max(5, seconds));
    }
}
