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
    @DisplayName("une étape ne démarre que quand TOUTES ses dépendances ont réussi")
    void dependances() {
        WorkflowDag dag = WorkflowDag.of(workflow(task(new StartTask(), "debut"), job("a", "debut"), job("b", "debut"),
                job("c", "a", "b"), task(new EndTask(), "fin", "c")));
        assertThat(dag.ready(Set.of(), Set.of())).extracting(Task::getName).containsExactly("debut");
        assertThat(dag.ready(Set.of("debut"), Set.of("debut"))).extracting(Task::getName).containsExactly("a", "b");
        assertThat(dag.ready(Set.of("debut", "a"), Set.of("debut", "a", "b"))).as("b pas fini : c attend").isEmpty();
        assertThat(dag.ready(Set.of("debut", "a", "b"), Set.of("debut", "a", "b"))).extracting(Task::getName).containsExactly("c");
        assertThat(dag.complete(Set.of("debut", "a", "b", "c"))).isFalse();
        assertThat(dag.complete(Set.of("debut", "a", "b", "c", "fin"))).isTrue();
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
    @DisplayName("2026-10-19 : les sept types du contrat sont admis, plus aucun 501 workflow-task/<x>")
    void tousLesTypesAdmis() {
        Workflow wf = workflow(task(new StartTask(), "debut"), job("a", "debut"), script("s", "echo ok", "a"),
                waitFor("w", 30, "s"), condition("c", "steps.a.status == 'succeeded'", "w"),
                sub("sw", "wf-enfant", "c"), error("e", "boum", "c"), task(new EndTask(), "fin", "sw"));
        wf.setId("wf-parent");
        WorkflowDag dag = WorkflowDag.of(wf);
        assertThat(dag.tasks()).hasSize(8);
        assertThat(dag.condition("c").references()).containsExactly("a");
    }

    @Test
    @DisplayName("champs propres : script vide, sous-workflow sans ref ou lui-même, attente sans ou avec deux échéances, condition vide → WORKFLOW_INVALID")
    void champsPropres() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(script("s", " ")))).isInstanceOf(InternalException.class).hasMessageContaining("sans script");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(script("s", "x".repeat(WorkflowDag.MAX_SCRIPT_LENGTH + 1))))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> WorkflowDag.of(workflow(sub("w", null)))).isInstanceOf(InternalException.class).hasMessageContaining("sans workflow");
        Workflow soiMeme = workflow(sub("w", "wf-1"));
        soiMeme.setId("wf-1");
        assertThatThrownBy(() -> WorkflowDag.of(soiMeme)).isInstanceOf(InternalException.class).hasMessageContaining("lui-même");
        TimeTask rien = task(new TimeTask(), "t");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(rien))).isInstanceOf(InternalException.class).hasMessageContaining("exactement un");
        TimeTask deux = waitFor("t", 5);
        deux.setUntil(java.time.Instant.parse("2026-10-20T00:00:00Z"));
        assertThatThrownBy(() -> WorkflowDag.of(workflow(deux))).isInstanceOf(InternalException.class).hasMessageContaining("exactement un");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(waitFor("t", WorkflowDag.MAX_WAIT_SECONDS + 1)))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> WorkflowDag.of(workflow(condition("c", "")))).isInstanceOf(InternalException.class).hasMessageContaining("sans expression");
    }

    @Test
    @DisplayName("une condition mal formée, ou qui cite une étape inconnue ou en AVAL, est refusée à la validation")
    void conditionsValidees() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.a.status ==", "a"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("expression invalide");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.fantome.status == 'succeeded'", "a"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("fantome");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), condition("c", "steps.b.status == 'succeeded'", "a"), job("b", "c"))))
                .as("b est en aval de c").isInstanceOf(InternalException.class).hasMessageContaining("en amont");
        // Un ancêtre indirect est permis.
        WorkflowDag.of(workflow(job("a"), job("b", "a"), condition("c", "steps.a.results.n > 0", "b")));
    }

    @Test
    @DisplayName("sauts : une étape qui dépend d'une condition sautée l'est ; une jonction dont une seule branche est sautée part")
    void sauts() {
        WorkflowDag dag = WorkflowDag.of(workflow(job("a"), condition("si", "steps.a.status == 'succeeded'", "a"),
                condition("sinon", "steps.a.status != 'succeeded'", "a"), job("b", "si"), job("b2", "b"), job("c", "sinon"),
                job("fin", "b2", "c")));
        Set<String> skipped = Set.of("sinon");
        assertThat(dag.skipped(dag.task("c"), skipped)).as("dépend d'une condition sautée").isTrue();
        assertThat(dag.skipped(dag.task("b"), skipped)).isFalse();
        assertThat(dag.skipped(dag.task("fin"), Set.of("sinon", "c"))).as("jonction : b2 a tourné").isFalse();
        assertThat(dag.skipped(dag.task("b2"), Set.of("si", "b"))).as("toutes ses dépendances sautées").isTrue();
        assertThat(dag.skipped(dag.task("a"), Set.of("si"))).as("sans dépendance : jamais sautée").isFalse();
        assertThat(dag.complete(Set.of("a", "si", "sinon", "b", "b2", "c", "fin"))).isTrue();
        assertThat(dag.ready(Set.of("a", "si", "sinon"), Set.of("a", "si", "sinon"))).extracting(Task::getName)
                .containsExactlyInAnyOrder("b", "c");
    }

    @Test
    @DisplayName("seules les étapes qui lancent un run se reprennent : une erreur ou une condition n'a qu'une tentative")
    void reprises() {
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
    @DisplayName("cycle, dépendance inconnue, nom en double, job absent : WORKFLOW_INVALID")
    void invalides() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a", "b"), job("b", "a")))).isInstanceOf(InternalException.class).hasMessageContaining("cycle");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a", "fantome")))).isInstanceOf(InternalException.class).hasMessageContaining("fantome");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(job("a"), job("a")))).isInstanceOf(InternalException.class).hasMessageContaining("double");
        JobTask sansRef = task(new JobTask(), "x");
        assertThatThrownBy(() -> WorkflowDag.of(workflow(sansRef))).isInstanceOf(InternalException.class).hasMessageContaining("ref");
        assertThatThrownBy(() -> WorkflowDag.of(workflow())).isInstanceOf(InternalException.class);
    }

    // ---- Lot L2 (2026-10-21) ----

    private static JobTask rule(JobTask task, String rule) {
        task.setTriggerRule(rule);
        return task;
    }

    @Test
    @DisplayName("timeout_seconds : 1 à 86400, sinon 400 WORKFLOW_INVALID")
    void timeoutBorne() {
        for (int invalide : new int[]{0, -5, 86401}) {
            JobTask a = job("a");
            a.setTimeoutSeconds(invalide);
            assertThatThrownBy(() -> WorkflowDag.of(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("timeout_seconds");
            assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("timeout_seconds");
        }
        for (int valide : new int[]{1, 86400}) {
            JobTask a = job("a");
            a.setTimeoutSeconds(valide);
            WorkflowDag.of(workflow(a));
        }
    }

    @Test
    @DisplayName("trigger_rule inconnue refusée, les trois connues acceptées")
    void triggerRuleValide() {
        assertThatThrownBy(() -> WorkflowDag.of(workflow(rule(job("a"), "toujours")))).isInstanceOf(InternalException.class).hasMessageContaining("trigger_rule");
        for (String rule : new String[]{null, "all_success", "all_done", "one_failed"}) {
            WorkflowDag.of(workflow(job("x"), rule(job("a", "x"), rule)));
        }
    }

    @Test
    @DisplayName("max_active_runs : au moins 1 à l'écriture")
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
    @DisplayName("un cron nomme sa cible (infrastructure ou device) à l'écriture ; un lancement manuel n'en exige pas")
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
    @DisplayName("all_done est prête dès que ses dépendances sont réglées (échec compris) ; all_success, non lancée si échec")
    void readyAvecRegles() {
        WorkflowDag dag = WorkflowDag.of(workflow(job("a"), job("b", "a"), rule(job("n", "a"), "all_done"), rule(job("alerte", "a"), "one_failed")));
        assertThat(dag.usesTriggerRules()).isTrue();
        assertThat(dag.ready(Set.of(), Set.of(), Set.of("a"))).as("a pas réglée").isEmpty();
        // a a échoué définitivement : réglée, pas réussie
        assertThat(dag.ready(Set.of("a"), Set.of("a"), Set.of("a"))).extracting(Task::getName).containsExactly("b", "n", "alerte");
        assertThat(dag.skipped(dag.task("n"), Set.of(), Set.of("a"))).isFalse();
        assertThat(dag.skipped(dag.task("alerte"), Set.of(), Set.of("a"))).isFalse();
        assertThat(dag.skipped(dag.task("alerte"), Set.of(), Set.of())).as("rien n'a échoué : one_failed est sautée").isTrue();
    }

    @Test
    @DisplayName("un graphe sans règle n'« utilise » pas les règles (chemin historique)")
    void sansRegle() {
        assertThat(WorkflowDag.of(workflow(job("a"), job("b", "a"))).usesTriggerRules()).isFalse();
    }

    @Test
    @DisplayName("paramètres : « nom=valeur », bornés ; nom, doublon, taille et nombre refusés")
    void parametres() {
        assertThat(WorkflowDag.parametersJson(WorkflowDag.parameters(List.of("a=1", "b.c-d=x y", "e=")))).isEqualTo("{\"a\":\"1\",\"b.c-d\":\"x y\",\"e\":\"\"}");
        assertThat(WorkflowDag.parametersJson(WorkflowDag.parameters(List.of("a=\"q\\\n")))).isEqualTo("{\"a\":\"\\\"q\\\\\\n\"}");
        assertThat(WorkflowDag.parameters(null)).isEmpty();
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("sans-egal"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("1mauvais=x"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("a=1", "a=2"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(List.of("a=" + "x".repeat(1025)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WorkflowDag.parameters(java.util.stream.IntStream.range(0, 65).mapToObj(i -> "p" + i + "=1").toList()))
                .isInstanceOf(IllegalArgumentException.class);
        JobTask a = job("a");
        a.setParameters(List.of("pas valide"));
        assertThatThrownBy(() -> WorkflowDag.of(workflow(a))).isInstanceOf(InternalException.class).hasMessageContaining("parameters");
    }
}
