// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.system.ApprovalTask;
import graal.systems.system.Task;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code approval} (ADR 0102) : the step waits, never polled, for {@code POST …/steps/{taskName}/decision}. The rendered
 * message is kept in the state, so the console shows what is asked.
 */
@Component
public class ApprovalStepExecutor implements StepExecutor {

    @Override
    public boolean supports(Task task) {
        return task instanceof ApprovalTask;
    }

    @Override
    public Mono<StepResult> start(StepCall call) {
        ApprovalTask task = (ApprovalTask) call.task();
        String message = call.render(task.getMessage());
        Map<String, Object> state = new LinkedHashMap<>();
        if (message != null) {
            state.put("message", message);
        }
        // Les approbateurs sont FIGÉS au démarrage : modifier le workflow pendant l'attente ne change pas qui décide.
        state.put("approvers", task.getApprovers() == null ? List.of() : List.copyOf(task.getApprovers()));
        state.put("forbid_self_approval", Boolean.TRUE.equals(task.getForbidSelfApproval()));
        return Mono.just(new StepResult.Pending(state, message == null || message.isBlank() ? "waiting for approval"
                : "waiting for approval: " + (message.length() > 500 ? message.substring(0, 500) + "…" : message), null));
    }
}
