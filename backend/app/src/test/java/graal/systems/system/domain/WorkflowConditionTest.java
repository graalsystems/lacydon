// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.domain.WorkflowCondition.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** La grammaire fermée des {@code ConditionTask} (2026-10-19) : rien n'y est exécuté. */
class WorkflowConditionTest {

    private static final Map<String, Outcome> OUTCOMES = Map.of(
            "extract", new Outcome("succeeded", Map.of("rows", 42, "ok", true, "mode", "full",
                    "nested", Map.of("ratio", 0.5))),
            "nom avec espace", new Outcome("succeeded", Map.of("n", 1)),
            "branche", new Outcome("skipped", Map.of()));

    private static boolean eval(String expression) {
        return WorkflowCondition.parse(expression).evaluate(OUTCOMES);
    }

    @Test
    @DisplayName("statuts, résultats, nombres par valeur, chaînes, booléens, null")
    void evaluation() {
        assertThat(eval("steps.extract.status == 'succeeded'")).isTrue();
        assertThat(eval("steps.branche.status == \"skipped\"")).isTrue();
        assertThat(eval("steps.extract.results.rows > 0")).isTrue();
        assertThat(eval("steps.extract.results.rows == 42.0")).as("nombres comparés par valeur").isTrue();
        assertThat(eval("steps.extract.results.rows >= 43")).isFalse();
        assertThat(eval("steps.extract.results.nested.ratio < 1")).isTrue();
        assertThat(eval("steps.extract.results.ok")).isTrue();
        assertThat(eval("!steps.extract.results.ok")).isFalse();
        assertThat(eval("steps.extract.results.mode == 'full' && steps.extract.results.rows != 0")).isTrue();
        assertThat(eval("steps.extract.results.mode == 'delta' || (steps.extract.results.rows > 10 && true)")).isTrue();
        assertThat(eval("steps.extract.results.absente == null")).as("clé absente = null, pas une erreur").isTrue();
        assertThat(eval("steps[\"nom avec espace\"].results['n'] == 1")).isTrue();
        assertThat(eval("steps.extract.results.rows == '42'")).as("jamais de conversion implicite").isFalse();
    }

    @Test
    @DisplayName("références collectées (les étapes citées)")
    void references() {
        assertThat(WorkflowCondition.parse("steps.a.status == 'x' || steps['b c'].results.k > 1 && steps.a.results.z")
                .references()).containsExactly("a", "b c");
    }

    @Test
    @DisplayName("une valeur qui ne se prête pas à l'opération fait ÉCHOUER l'évaluation")
    void erreursDEvaluation() {
        assertThatThrownBy(() -> eval("steps.extract.results.rows")).hasMessageContaining("booléen");
        assertThatThrownBy(() -> eval("steps.extract.results.mode > 3")).hasMessageContaining("compare");
        assertThatThrownBy(() -> WorkflowCondition.parse("steps.ailleurs.status == 'x'").evaluate(OUTCOMES))
                .hasMessageContaining("pas terminée");
    }

    @Test
    @DisplayName("grammaire fermée : tout le reste est refusé à l'analyse (aucun appel, aucune variable libre)")
    void grammaireFermee() {
        for (String refused : new String[]{
                "", "steps.a", "steps.a.statut == 'x'", "steps.a.results", "Runtime.getRuntime().exec('id')",
                "T(java.lang.Runtime).getRuntime()", "steps.a.status = 'x'", "steps.a.status == 'x", "(true",
                "true true", "steps.a.status == 'x' ; true", "${env.HOME}", "1.2.3 == 1", "x".repeat(WorkflowCondition.MAX_LENGTH + 1),
                "(".repeat(40) + "true" + ")".repeat(40)}) {
            assertThatThrownBy(() -> WorkflowCondition.parse(refused)).as(refused).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("results / outputs (2026-11-05) : les résultats du run de l'étape elle-même ; requis, une lecture absente échoue ; la raison dit ce qui a été lu")
    void ownResults() {
        Map<String, Object> results = Map.of("rows_extracted", 0, "mode", "full", "files", java.util.List.of("a", "b"));
        java.util.Set<String> own = WorkflowCondition.OWN_RESULTS;
        WorkflowCondition.Context context = new WorkflowCondition.Context(OUTCOMES,
                Map.of("results", results, "outputs", results), own);
        assertThat(WorkflowCondition.parse("results.rows_extracted == 0 && outputs.mode == 'full'").evaluate(context)).isTrue();
        assertThat(WorkflowCondition.parse("len(outputs.files) == 2 && results.files[1] == 'b'").evaluate(context)).isTrue();
        WorkflowCondition atLeast = WorkflowCondition.parse("results.rows_extracted >= 100 && steps.extract.results.rows > 0");
        assertThat(atLeast.evaluate(context)).isFalse();
        assertThat(atLeast.describeReads(context, own)).isEqualTo("results.rows_extracted = 0");
        assertThat(WorkflowCondition.parse("results.mode == 'x' || results['a b'] == 1").describeReads(context, own))
                .isEqualTo("results.mode = \"full\", results[\"a b\"] = absent");
        assertThatThrownBy(() -> WorkflowCondition.parse("results.absente == null").evaluate(context))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("results.absente is absent");
        assertThat(WorkflowCondition.parse("results.absente == null").evaluate(new WorkflowCondition.Context(OUTCOMES,
                Map.of("results", results)))).as("hors condition de réussite : absente = null, comme ailleurs").isTrue();
        assertThatThrownBy(() -> WorkflowCondition.parse("results == 1")).hasMessageContaining("une clé est attendue");
        assertThat(WorkflowCondition.parse("results.x > 0 && outputs.y").roots()).containsExactly("results", "outputs");
    }
}
