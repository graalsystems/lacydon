// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.AgentTask;
import graal.systems.system.ApprovalTask;
import graal.systems.system.CatalogTask;
import graal.systems.system.ConditionTask;
import graal.systems.system.HttpTask;
import graal.systems.system.InferenceTask;
import graal.systems.system.JobTask;
import graal.systems.system.ScriptTask;
import graal.systems.system.Task;
import graal.systems.system.WaitTask;
import graal.systems.system.Workflow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0102: validation of the new step types, templates, for_each, locks and targets. */
class WorkflowDagStepsTest {

    private static <T extends Task> T step(T task, String name, Consumer<T> setup, String... depends) {
        task.setName(name);
        task.setDepends(depends.length == 0 ? null : List.of(depends));
        setup.accept(task);
        return task;
    }

    private static HttpTask http(String name, Consumer<HttpTask> setup, String... depends) {
        return step(new HttpTask(), name, t -> {
            t.setConnectionId("c-1");
            setup.accept(t);
        }, depends);
    }

    private static void refused(Workflow workflow, String message) {
        assertThatThrownBy(() -> {
            WorkflowDag.checkWritable(workflow);
            WorkflowDag.of(workflow);
        }).hasMessageContaining(message);
    }

    @Test
    @DisplayName("a complete graph of all types is accepted; its levels say what starts in parallel")
    void acceptedAndLevels() {
        Workflow wf = workflow(
                job("extract"),
                http("api", t -> t.setPath("/v1/{{ steps.extract.outputs.table }}"), "extract"),
                step(new AgentTask(), "agent", t -> t.setPrompt("Summarize {{ steps.api.outputs.body | json }}"), "api"),
                step(new InferenceTask(), "score", t -> {
                    t.setProvider("endpoint");
                    t.setEndpointId("ep-1");
                    t.setInput("{{ steps.extract.outputs.batch }}");
                }, "extract"),
                step(new CatalogTask(), "quality", t -> {
                    t.setConnectionId("om");
                    t.setAction("check_quality");
                    t.setEntity("pg.analytics.marts.{{ params.table }}");
                }, "extract"),
                step(new WaitTask(), "landed", t -> {
                    t.setSensor("object");
                    t.setBucketId("b-1");
                    t.setPrefix("raw/{{ run.logical_date }}/");
                    t.setTimeoutSeconds(7 * 86_400);
                }),
                step(new ApprovalTask(), "go", t -> t.setMessage("{{ steps.agent.outputs.text }}"), "agent", "score", "quality", "landed"),
                step(job("publish", "go"), "publish", t -> {
                    t.setForEach("{{ steps.extract.outputs.files }}");
                    t.setParameters(List.of("file={{ item }}"));
                    t.setLock("analytics");
                }, "go", "extract"));
        WorkflowDag.checkWritable(wf);
        WorkflowDag dag = WorkflowDag.of(wf);
        assertThat(dag.levels()).containsExactly(List.of("extract", "landed"), List.of("api", "score", "quality"), List.of("agent"),
                List.of("go"), List.of("publish"));
    }

    @Test
    @DisplayName("explicit refusals: destination, headers, providers, mandatory fields, bounds")
    void refusals() {
        refused(workflow(step(new HttpTask(), "h", t -> {
        })), "exactly one of connection_id and url");
        refused(workflow(http("h", t -> t.setHeaders(Map.of("Authorization", "x")))), "refused");
        refused(workflow(http("h", t -> t.setMethod("TRACE"))), "unknown method 'TRACE'");
        refused(workflow(step(new AgentTask(), "a", t -> t.setProvider("a2a"))), "prompt is required");
        // ADR 0102 §7: llm and a2a only; a removed or made-up provider is refused by naming it.
        refused(workflow(step(new AgentTask(), "a", t -> {
            t.setProvider("platform_third");
            t.setPrompt("p");
            t.setConnectionId("c");
        })), "unknown provider 'platform_third' (a2a, llm)");
        refused(workflow(step(new InferenceTask(), "i", t -> t.setProvider("kserve_v2"))), "connection_id is required");
        refused(workflow(step(new CatalogTask(), "c", t -> {
            t.setConnectionId("om");
            t.setAction("add_lineage");
            t.setEntity("x");
        })), "upstream");
        refused(workflow(step(new WaitTask(), "w", t -> {
            t.setSensor("run");
            t.setJobId("j");
            t.setSince("yesterday");
        })), "since");
        refused(workflow(step(new WaitTask(), "w", t -> {
            t.setSensor("http");
            t.setUrl("https://x");
            t.setTimeoutSeconds(8 * 86_400);
        })), "timeout_seconds between 1 and 604800");
        refused(workflow(http("h", t -> t.setTimeoutSeconds(2 * 86_400))), "timeout_seconds between 1 and 86400");
    }

    @Test
    @DisplayName("templates: only upstream steps, item only under for_each, response only in a call condition")
    void templates() {
        refused(workflow(job("a"), http("h", t -> t.setPath("/{{ steps.b.outputs.x }}"), "a"), job("b")), "cites 'b', which is not upstream");
        refused(workflow(http("h", t -> t.setBody("{{ item }}"))), "for_each");
        refused(workflow(http("h", t -> t.setPath("/{{ response.status }}"))), "response");
        refused(workflow(http("h", t -> t.setPath("/{{ steps.a.outputs.x"))), "invalid template");
        WorkflowDag.of(workflow(http("h", t -> t.setSuccessCondition("response.status == 200 && response.body.ok"))));
    }

    @Test
    @DisplayName("for_each, lock, target, run cap")
    void fanOutLockTarget() {
        refused(workflow(step(new ApprovalTask(), "a", t -> t.setForEach("[1]"))), "for_each is not allowed");
        refused(workflow(step(job("a"), "a", t -> t.setForEach("not json"))), "JSON array");
        refused(workflow(step(job("a"), "a", t -> {
            t.setForEach("[1]");
            t.setMaxParallel(65);
        })), "max_parallel between 1 and 64");
        refused(workflow(step(job("a"), "a", t -> t.setForEach("[1]")), job("a[0]")), "reserved for the items");
        refused(workflow(step(job("a"), "a", t -> t.setLock("a lock"))), "lock");
        refused(workflow(http("h", t -> t.setInfrastructureId("infra"))), "job or script");
        refused(workflow(step(job("a"), "a", t -> {
            t.setInfrastructureId("i");
            t.setDeviceId("d");
        })), "at most one");
        Workflow wf = workflow(job("a"));
        wf.setMaxParallelTasks(0);
        refused(wf, "max_parallel_tasks");
    }

    @Test
    @DisplayName("only call steps are retried, not a sensor or an approval")
    void attempts() {
        assertThat(WorkflowDag.maxAttempts(http("h", t -> t.setRetries(2)))).isEqualTo(3);
        assertThat(WorkflowDag.maxAttempts(step(new WaitTask(), "w", t -> t.setRetries(2)))).isEqualTo(1);
        assertThat(WorkflowDag.external(step(new ApprovalTask(), "a", t -> {
        }))).isTrue();
        assertThat(WorkflowDag.external(new JobTask())).isFalse();
    }

    @Test
    @DisplayName("success_condition of a job or a script (2026-11-05): syntax and roots checked AT WRITE TIME, cited steps upstream")
    void successConditionOfAJobOrAScript() {
        // On write (checkWritable alone, what creation and PATCH do): 400 WORKFLOW_INVALID.
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.rows >=")))))
                .hasMessageContaining("success_condition invalid");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results >= 1")))))
                .hasMessageContaining("a key is expected");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("response.status == 200")))))
                .hasMessageContaining("reads response");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(new ScriptTask(), "s", t -> {
            t.setScript("echo");
            t.setSuccessCondition("rows > 1");
        })))).hasMessageContaining("success_condition invalid").hasMessageContaining("unknown name 'rows'");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.region == item")))))
                .hasMessageContaining("for_each");
        // In the graph: cited steps are upstream, never the step itself.
        refused(workflow(step(job("a"), "a", t -> t.setSuccessCondition("steps.a.outputs.rows > 0"))), "cites 'a', which is not upstream");
        refused(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.rows > steps.b.outputs.rows")), job("b")),
                "cites 'b', which is not upstream");
        // results / outputs exist only there: neither in a condition, nor in a template, nor in a call's condition.
        refused(workflow(job("a"), step(new ConditionTask(), "c", t -> t.setExpression("results.rows > 0"), "a")), "reads results");
        refused(workflow(http("h", t -> t.setPath("/{{ outputs.rows }}"))), "reads outputs");
        refused(workflow(http("h", t -> t.setSuccessCondition("results.rows > 0"))), "reads results");
        // Accepted: outputs aliases, upstream steps, params, item under for_each, script.
        Workflow ok = workflow(job("a"),
                step(job("b"), "b", t -> t.setSuccessCondition("results.mode == params.mode && steps.a.status == 'succeeded'"), "a"),
                step(job("c"), "c", t -> {
                    t.setForEach("[\"eu\"]");
                    t.setSuccessCondition("outputs.region == item && len(outputs.files) > 0");
                }, "b"),
                step(new ScriptTask(), "s", t -> {
                    t.setScript("echo");
                    t.setSuccessCondition("results.ok");
                }, "c"));
        WorkflowDag.checkWritable(ok);
        WorkflowDag.of(ok);
        assertThat(WorkflowDag.successCondition(ok.getTasks().get(1))).startsWith("results.mode");
        assertThat(WorkflowDag.successCondition(http("h", t -> t.setSuccessCondition("response.status == 200")))).isNull();
    }
}
