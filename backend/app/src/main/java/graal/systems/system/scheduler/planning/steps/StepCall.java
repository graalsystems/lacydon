// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.core.Tenant;
import graal.systems.system.Task;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.domain.WorkflowCondition;
import graal.systems.system.domain.WorkflowTemplate;

import java.time.Instant;
import java.util.Map;

/**
 * One call of an external step (ADR 0102) : the step, its attempt row, its saved state and the context its templates
 * render against.
 */
public record StepCall(Tenant tenant, Workflow workflow, WorkflowRun run, Task task, WorkflowRunStep step,
                       Map<String, Object> state, WorkflowCondition.Context context, Instant now) {

    public StepCall {
        state = state == null ? Map.of() : state;
    }

    /** A template rendered as text ; {@code null} stays {@code null}. */
    public String render(String template) {
        if (template == null) {
            return null;
        }
        return WorkflowTemplate.isTemplate(template) ? WorkflowTemplate.parse(template).render(this.context) : template;
    }

    /** A template rendered as text, each placeholder escaped (see {@link WorkflowTemplate#render(WorkflowCondition.Context, java.util.function.UnaryOperator)}). */
    public String render(String template, java.util.function.UnaryOperator<String> escape) {
        if (template == null) {
            return null;
        }
        return WorkflowTemplate.isTemplate(template) ? WorkflowTemplate.parse(template).render(this.context, escape) : template;
    }

    /** A URL path : the rendered values are path segments, never a {@code /}, {@code ?} or {@code ..} of their own. */
    public String renderPath(String template) {
        return render(template, WorkflowTemplate::pathSegment);
    }

    /** A template rendered as a typed value when it is a single placeholder. */
    public Object value(String template) {
        if (template == null) {
            return null;
        }
        return WorkflowTemplate.isTemplate(template) ? WorkflowTemplate.parse(template).value(this.context) : template;
    }

    public String projectId() {
        return this.run.getProjectId();
    }

    /** A saved state value as text. */
    public String stateText(String key) {
        Object value = this.state.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
