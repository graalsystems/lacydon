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

/** ADR 0102 : la validation des nouveaux types d'étape, des gabarits, de for_each, des verrous et des cibles. */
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
    @DisplayName("un graphe complet de tous les types est accepté ; ses niveaux disent ce qui part en parallèle")
    void acceptedAndLevels() {
        Workflow wf = workflow(
                job("extract"),
                http("api", t -> t.setPath("/v1/{{ steps.extract.outputs.table }}"), "extract"),
                step(new AgentTask(), "agent", t -> t.setPrompt("Résume {{ steps.api.outputs.body | json }}"), "api"),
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
    @DisplayName("refus nommés : destination, en-têtes, fournisseurs, champs obligatoires, bornes")
    void refusals() {
        refused(workflow(step(new HttpTask(), "h", t -> {
        })), "exactement un de connection_id et url");
        refused(workflow(http("h", t -> t.setHeaders(Map.of("Authorization", "x")))), "refusé");
        refused(workflow(http("h", t -> t.setMethod("TRACE"))), "method « TRACE » inconnu");
        refused(workflow(step(new AgentTask(), "a", t -> t.setProvider("a2a"))), "prompt est obligatoire");
        // ADR 0102 §7 : llm et a2a seulement ; un fournisseur retiré ou inventé est refusé en le nommant.
        refused(workflow(step(new AgentTask(), "a", t -> {
            t.setProvider("plateforme_tierce");
            t.setPrompt("p");
            t.setConnectionId("c");
        })), "provider « plateforme_tierce » inconnu (a2a, llm)");
        refused(workflow(step(new InferenceTask(), "i", t -> t.setProvider("kserve_v2"))), "connection_id est obligatoire");
        refused(workflow(step(new CatalogTask(), "c", t -> {
            t.setConnectionId("om");
            t.setAction("add_lineage");
            t.setEntity("x");
        })), "upstream");
        refused(workflow(step(new WaitTask(), "w", t -> {
            t.setSensor("run");
            t.setJobId("j");
            t.setSince("hier");
        })), "since");
        refused(workflow(step(new WaitTask(), "w", t -> {
            t.setSensor("http");
            t.setUrl("https://x");
            t.setTimeoutSeconds(8 * 86_400);
        })), "timeout_seconds entre 1 et 604800");
        refused(workflow(http("h", t -> t.setTimeoutSeconds(2 * 86_400))), "timeout_seconds entre 1 et 86400");
    }

    @Test
    @DisplayName("gabarits : seules les étapes en amont, item seulement sous for_each, response seulement dans une condition d'appel")
    void templates() {
        refused(workflow(job("a"), http("h", t -> t.setPath("/{{ steps.b.outputs.x }}"), "a"), job("b")), "« b », qui n'est pas en amont");
        refused(workflow(http("h", t -> t.setBody("{{ item }}"))), "for_each");
        refused(workflow(http("h", t -> t.setPath("/{{ response.status }}"))), "response");
        refused(workflow(http("h", t -> t.setPath("/{{ steps.a.outputs.x"))), "gabarit invalide");
        WorkflowDag.of(workflow(http("h", t -> t.setSuccessCondition("response.status == 200 && response.body.ok"))));
    }

    @Test
    @DisplayName("for_each, verrou, cible, plafond du run")
    void fanOutLockTarget() {
        refused(workflow(step(new ApprovalTask(), "a", t -> t.setForEach("[1]"))), "for_each n'est pas permis");
        refused(workflow(step(job("a"), "a", t -> t.setForEach("pas du json"))), "tableau JSON");
        refused(workflow(step(job("a"), "a", t -> {
            t.setForEach("[1]");
            t.setMaxParallel(65);
        })), "max_parallel entre 1 et 64");
        refused(workflow(step(job("a"), "a", t -> t.setForEach("[1]")), job("a[0]")), "réservé aux éléments");
        refused(workflow(step(job("a"), "a", t -> t.setLock("un verrou"))), "lock");
        refused(workflow(http("h", t -> t.setInfrastructureId("infra"))), "job ou script");
        refused(workflow(step(job("a"), "a", t -> {
            t.setInfrastructureId("i");
            t.setDeviceId("d");
        })), "au plus un");
        Workflow wf = workflow(job("a"));
        wf.setMaxParallelTasks(0);
        refused(wf, "max_parallel_tasks");
    }

    @Test
    @DisplayName("seules les étapes d'appel se reprennent, pas un capteur ni une approbation")
    void attempts() {
        assertThat(WorkflowDag.maxAttempts(http("h", t -> t.setRetries(2)))).isEqualTo(3);
        assertThat(WorkflowDag.maxAttempts(step(new WaitTask(), "w", t -> t.setRetries(2)))).isEqualTo(1);
        assertThat(WorkflowDag.external(step(new ApprovalTask(), "a", t -> {
        }))).isTrue();
        assertThat(WorkflowDag.external(new JobTask())).isFalse();
    }

    @Test
    @DisplayName("success_condition d'un job ou d'un script (2026-11-05) : syntaxe et racines vérifiées À L'ÉCRITURE, étapes citées en amont")
    void successConditionOfAJobOrAScript() {
        // À l'écriture (checkWritable seul, ce que font la création et le PATCH) : 400 WORKFLOW_INVALID.
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.rows >=")))))
                .hasMessageContaining("success_condition invalide");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results >= 1")))))
                .hasMessageContaining("une clé est attendue");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("response.status == 200")))))
                .hasMessageContaining("lit response");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(new ScriptTask(), "s", t -> {
            t.setScript("echo");
            t.setSuccessCondition("rows > 1");
        })))).hasMessageContaining("success_condition invalide").hasMessageContaining("nom inconnu « rows »");
        assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.region == item")))))
                .hasMessageContaining("for_each");
        // Au graphe : les étapes citées sont en amont, jamais l'étape elle-même.
        refused(workflow(step(job("a"), "a", t -> t.setSuccessCondition("steps.a.outputs.rows > 0"))), "« a », qui n'est pas en amont");
        refused(workflow(step(job("a"), "a", t -> t.setSuccessCondition("results.rows > steps.b.outputs.rows")), job("b")),
                "« b », qui n'est pas en amont");
        // results / outputs n'existent que là : ni dans une condition, ni dans un gabarit, ni dans la condition d'un appel.
        refused(workflow(job("a"), step(new ConditionTask(), "c", t -> t.setExpression("results.rows > 0"), "a")), "lit results");
        refused(workflow(http("h", t -> t.setPath("/{{ outputs.rows }}"))), "lit outputs");
        refused(workflow(http("h", t -> t.setSuccessCondition("results.rows > 0"))), "lit results");
        // Acceptées : alias outputs, étapes en amont, params, item sous for_each, script.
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
