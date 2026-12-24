// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalException;
import graal.systems.system.ConditionTask;
import graal.systems.system.EndTask;
import graal.systems.system.ErrorTask;
import graal.systems.system.JobTask;
import graal.systems.system.ScriptTask;
import graal.systems.system.StartTask;
import graal.systems.system.Task;
import graal.systems.system.TimeTask;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class WorkflowDagTest {

    static <T extends Task> T task(T task, String name, String... depends) {
        task.setName(name);
        task.setDepends(List.of(depends));
        return task;
    }

    public static JobTask job(String name, String... depends) {
        JobTask task = task(new JobTask(), name, depends);
        task.setRef("job-" + name);
        return task;
    }

    public static Workflow workflow(Task... tasks) {
        Workflow workflow = new Workflow();
        workflow.setTasks(List.of(tasks));
        return workflow;
    }

    @Test
    @DisplayName("a step only starts when ALL its dependencies have succeeded")
    void dependencies() {
        WorkflowDag dag = WorkflowDag.of(workflow(task(new StartTask(), "start"), job("a", "start"), job("b", "start"),
                job("c", "a", "b"), task(new EndTask(), "end", "c")));
        assertThat(dag.ready(Set.of(), Set.of())).extracting(Task::getName).containsExactly("start");
        assertThat(dag.ready(Set.of("start"), Set.of("start"))).extracting(Task::getName).containsExactly("a", "b");
        assertThat(dag.ready(Set.of("start", "a"), Set.of("start", "a", "b"))).as("b not finished: c waits").isEmpty();
        assertThat(dag.ready(Set.of("start", "a", "b"), Set.of("start", "a", "b"))).extracting(Task::getName).containsExactly("c");
        assertThat(dag.complete(Set.of("start", "a", "b", "c"))).isFalse();
        assertThat(dag.complete(Set.of("start", "a", "b", "c", "end"))).isTrue();
    }

    public static ScriptTask script(String name, String script, String... depends) {
        ScriptTask task = task(new ScriptTask(), name, depends);
        task.setScript(script);
        return task;
    }

    public static WorkflowTask sub(String name, String ref, String... depends) {
        WorkflowTask task = task(new WorkflowTask(), name, depends);
        task.setRef(ref);
        return task;
    }

    public static ConditionTask condition(String name, String expression, String... depends) {
        ConditionTask task = task(new ConditionTask(), name, depends);
        task.setExpression(expression);
        return task;
    }

    public static TimeTask waitFor(String name, int seconds, String... depends) {
        TimeTask task = task(new TimeTask(), name, depends);
        task.setDurationSeconds(seconds);
        return task;
    }

    public static ErrorTask error(String name, String message, String... depends) {
        ErrorTask task = task(new ErrorTask(), name, depends);
        task.setMessage(message);
        return task;
    }

    @Test
    @DisplayName("2026-10-19: the seven types of the contract are accepted, no more 501 workflow-task/<x>")
    void allAdmittedTypes() {
        Workflow wf = workflow(task(new StartTask(), "start"), job("a", "start"), script("s", "echo ok", "a"),
                waitFor("w", 30, "s"), condition("c", "steps.a.status == 'succeeded'", "w"),
                sub("sw", "wf-child", "c"), error("e", "boum", "c"), task(new EndTask(), "end", "sw"));
        wf.setId("wf-parent");
        WorkflowDag dag = WorkflowDag.of(wf);
        assertThat(dag.tasks()).hasSize(8);
        assertThat(dag.condition("c").references()).containsExactly("a");
    }

    @Test
    @DisplayName("own fields: empty script, sub-workflow without ref or itself, wait with no or two deadlines, empty condition → WORKFLOW_INVALID")
    void ownFields() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(script("s", " ")))).isInstanceOf(InternalException.class).hasMessageContaining("without a script");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(script("s", "x".repeat(WorkflowDag.MAX_SCRIPT_LENGTH + 1))))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> WorkflowDag.of(workflow(sub("w", null)))).isInstanceOf(InternalException.class).hasMessageContaining("without a workflow");
        Workflow selfReference = workflow(sub("w", "wf-1"));
        selfReference.setId("wf-1");
        assertThatThrownBy(() -> WorkflowDag.of(selfReference)).isInstanceOf(InternalException.class).hasMessageContaining("itself");
        TimeTask nothing = task(new TimeTask(), "t");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(nothing))).isInstanceOf(InternalException.class).hasMessageContaining("exactly one");
        TimeTask two = waitFor("t", 5);
        two.setUntil(java.time.Instant.parse("2026-10-20T00:00:00Z"));
        assertThatThrownBy(() -> WorkflowDag.of(workflow(two))).isInstanceOf(InternalException.class).hasMessageContaining("exactly one");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(waitFor("t", WorkflowDag.MAX_WAIT_SECONDS + 1)))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> WorkflowDag.of(workflow(condition("c", "")))).isInstanceOf(InternalException.class).hasMessageContaining("without an expression");
    }

    @Test
    @DisplayName("a malformed condition, or one that cites an unknown or DOWNSTREAM step, is refused at validation")
    void conditionsValidated() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.a.status ==", "a"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("invalid expression");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.ghost.status == 'succeeded'", "a"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("ghost");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.b.status == 'succeeded'", "a"), job("b", "c"))))
                .as("b is downstream of c").isInstanceOf(InternalException.class).hasMessageContaining("upstream");
        // An indirect ancestor is allowed.
        WorkflowDag.of(workflow(job("a"), job("b", "a"), condition("c", "steps.a.results.n > 0", "b")));
    }

    @Test
    @DisplayName("skips: a step that depends on a skipped condition is skipped; a join with only one branch skipped starts")
    void skips() {
        WorkflowDag dag = WorkflowDag.of(workflow(job("a"), condition("when", "steps.a.status == 'succeeded'", "a"),
                condition("otherwise", "steps.a.status != 'succeeded'", "a"), job("b", "when"), job("b2", "b"), job("c", "otherwise"),
                job("end", "b2", "c")));
        Set<String> skipped = Set.of("otherwise");
        assertThat(dag.skipped(dag.task("c"), skipped)).as("depends on a skipped condition").isTrue();
        assertThat(dag.skipped(dag.task("b"), skipped)).isFalse();
        assertThat(dag.skipped(dag.task("end"), Set.of("otherwise", "c"))).as("join: b2 has run").isFalse();
        assertThat(dag.skipped(dag.task("b2"), Set.of("when", "b"))).as("all its dependencies skipped").isTrue();
        assertThat(dag.skipped(dag.task("a"), Set.of("when"))).as("without a dependency: never skipped").isFalse();
        assertThat(dag.complete(Set.of("a", "when", "otherwise", "b", "b2", "c", "end"))).isTrue();
        assertThat(dag.ready(Set.of("a", "when", "otherwise"), Set.of("a", "when", "otherwise"))).extracting(Task::getName)
                .containsExactlyInAnyOrder("b", "c");
    }

    @Test
    @DisplayName("only steps that launch a run are retried: an error or a condition has a single attempt")
    void retries() {
        ErrorTask e = error("e", "x");
        e.setRetries(3);
        JobTask a = job("a");
        a.setRetries(3);
        ScriptTask s = script("s", "true");
        s.setRetries(2);
        assertThat(WorkflowDag.maxAttempts(e)).isEqualTo(1);
        assertThat(WorkflowDag.maxAttempts(a)).isEqualTo(4);
        assertThat(WorkflowDag.maxAttempts(s)).isEqualTo(3);
    }

    @Test
    @DisplayName("cycle, unknown dependency, duplicate name, absent job: WORKFLOW_INVALID")
    void invalidOnes() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a", "b"), job("b", "a")))).isInstanceOf(InternalException.class).hasMessageContaining("cycle");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a", "ghost")))).isInstanceOf(InternalException.class).hasMessageContaining("ghost");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), job("a")))).isInstanceOf(InternalException.class).hasMessageContaining("duplicate");
        JobTask withoutRef = task(new JobTask(), "x");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(withoutRef))).isInstanceOf(InternalException.class).hasMessageContaining("ref");
        assertThatThrownBy(() -> WorkflowDag.of(workflow())).isInstanceOf(InternalException.class);
    }

    // ---- Lot L2 (2026-10-21) ----

    private static JobTask rule(JobTask task, String rule) {
        task.setTriggerRule(rule);
        return task;
    }

    @Test
    @DisplayName("timeout_seconds: 1 to 86400, otherwise 400 WORKFLOW_INVALID")
    void timeoutBounds() {
        for (int invalid : new int[]{0, -5, 86401}) {
            JobTask a = job("a");
            a.setTimeoutSeconds(invalid);
            assertThatThrownBy(() -> WorkflowDag.of(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("timeout_seconds");
            assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("timeout_seconds");
        }
        for (int valid : new int[]{1, 86400}) {
            JobTask a = job("a");
            a.setTimeoutSeconds(valid);
            WorkflowDag.of(workflow(a));
        }
    }

    @Test
    @DisplayName("unknown trigger_rule refused, the three known ones accepted")
    void validTriggerRule() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(rule(job("a"), "always_so")))).isInstanceOf(InternalException.class).hasMessageContaining("trigger_rule");
        for (String rule : new String[]{null, "all_success", "all_done", "one_failed"}) {
            WorkflowDag.of(workflow(job("x"), rule(job("a", "x"), rule)));
        }
    }

    @Test
    @DisplayName("max_active_runs: at least 1 at write time")
    void maxActiveRuns() {
        Workflow wf = workflow(job("a"));
        wf.setMaxActiveRuns(0);
        assertThatThrownBy(() -> WorkflowDag.checkWritable(wf)).isInstanceOf(InternalException.class).hasMessageContaining("max_active_runs");
        wf.setMaxActiveRuns(1);
        WorkflowDag.checkWritable(wf);
        wf.setMaxActiveRuns(null);
        WorkflowDag.checkWritable(wf);
    }

    @Test
    @DisplayName("a cron names its target (infrastructure or device) at write time; a manual launch does not require one")
    void cronNeedsATarget() {
        Workflow wf = workflow(job("a"));
        graal.systems.system.CronSchedule cron = new graal.systems.system.CronSchedule();
        cron.setCron(graal.systems.system.Crons.parse("0 6 * * *"));
        wf.setSchedule(cron);
        assertThatThrownBy(() -> WorkflowDag.checkWritable(wf)).isInstanceOf(InternalException.class).hasMessageContaining("infrastructure_id");
        cron.setDeviceId("dev_a");
        WorkflowDag.checkWritable(wf);
        cron.setDeviceId(null);
        cron.setInfrastructureId("inf_a");
        WorkflowDag.checkWritable(wf);
        wf.setSchedule(new graal.systems.system.RunOnceSchedule());
        WorkflowDag.checkWritable(wf);
    }

    @Test
    @DisplayName("all_done is ready as soon as its dependencies are settled (failure included); all_success, not launched if failure")
    void readyWithRules() {
        WorkflowDag dag = WorkflowDag.of(workflow(job("a"), job("b", "a"), rule(job("n", "a"), "all_done"), rule(job("alert", "a"), "one_failed")));
        assertThat(dag.usesTriggerRules()).isTrue();
        assertThat(dag.ready(Set.of(), Set.of(), Set.of("a"))).as("a not settled").isEmpty();
        // a failed definitively: settled, not succeeded
        assertThat(dag.ready(Set.of("a"), Set.of("a"), Set.of("a"))).extracting(Task::getName).containsExactly("b", "n", "alert");
        assertThat(dag.skipped(dag.task("n"), Set.of(), Set.of("a"))).isFalse();
        assertThat(dag.skipped(dag.task("alert"), Set.of(), Set.of("a"))).isFalse();
        assertThat(dag.skipped(dag.task("alert"), Set.of(), Set.of())).as("nothing failed: one_failed is skipped").isTrue();
    }

    @Test
    @DisplayName("a graph without rules does not 'use' the rules (historical path)")
    void withoutRule() {
        assertThat(WorkflowDag.of(workflow(job("a"), job("b", "a"))).usesTriggerRules()).isFalse();
    }

    @Test
    @DisplayName("parameters: 'name=value', bounded; name, duplicate, size and number refused")
    void params() {
        assertThat(WorkflowDag.parametersJson(WorkflowDag.parameters(List.of("a=1", "b.c-d=x y", "e=")))).isEqualTo("{\"a\":\"1\",\"b.c-d\":\"x y\",\"e\":\"\"}");
        assertThat(WorkflowDag.parametersJson(WorkflowDag.parameters(List.of("a=\"q\\\n")))).isEqualTo("{\"a\":\"\\\"q\\\\\\n\"}");
        assertThat(WorkflowDag.parameters(null)).isEmpty();
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("without-equals"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("1bad=x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("a=1", "a=2"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("a=" + "x".repeat(1025)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(java.util.stream.IntStream.range(0, 65).mapToObj(i -> "p" + i + "=1").toList()))
                .isInstanceOf(IllegalArgumentException.class);
        JobTask a = job("a");
        a.setParameters(List.of("not valid"));
        assertThatThrownBy(() -> WorkflowDag.of(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("parameters");
    }
}
