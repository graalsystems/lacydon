// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.domain.WorkflowCondition.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The closed grammar of {@code ConditionTask}s (2026-10-19): nothing in it is executed. */
class WorkflowConditionTest {

    private static final Map<String, Outcome> OUTCOMES = Map.of(
            "extract", new Outcome("succeeded", Map.of("rows", 42, "ok", true, "mode", "full",
                    "nested", Map.of("ratio", 0.5))),
            "name with space", new Outcome("succeeded", Map.of("n", 1)),
            "branch", new Outcome("skipped", Map.of()));

    private static boolean eval(String expression) {
        return WorkflowCondition.parse(expression).evaluate(OUTCOMES);
    }

    @Test
    @DisplayName("statuses, results, numbers by value, strings, booleans, null")
    void evaluation() {
        assertThat(eval("steps.extract.status == 'succeeded'")).isTrue();
        assertThat(eval("steps.branch.status == \"skipped\"")).isTrue();
        assertThat(eval("steps.extract.results.rows > 0")).isTrue();
        assertThat(eval("steps.extract.results.rows == 42.0")).as("numbers compared by value").isTrue();
        assertThat(eval("steps.extract.results.rows >= 43")).isFalse();
        assertThat(eval("steps.extract.results.nested.ratio < 1")).isTrue();
        assertThat(eval("steps.extract.results.ok")).isTrue();
        assertThat(eval("!steps.extract.results.ok")).isFalse();
        assertThat(eval("steps.extract.results.mode == 'full' && steps.extract.results.rows != 0")).isTrue();
        assertThat(eval("steps.extract.results.mode == 'delta' || (steps.extract.results.rows > 10 && true)")).isTrue();
        assertThat(eval("steps.extract.results.absent == null")).as("absent key = null, not an error").isTrue();
        assertThat(eval("steps[\"name with space\"].results['n'] == 1")).isTrue();
        assertThat(eval("steps.extract.results.rows == '42'")).as("never an implicit conversion").isFalse();
    }

    @Test
    @DisplayName("references collected (the cited steps)")
    void references() {
        assertThat(WorkflowCondition.parse("steps.a.status == 'x' || steps['b c'].results.k > 1 && steps.a.results.z")
                .references()).containsExactly("a", "b c");
    }

    @Test
    @DisplayName("a value that does not lend itself to the operation makes the evaluation FAIL")
    void evaluationErrors() {
        assertThatThrownBy(() -> eval("steps.extract.results.rows")).hasMessageContaining("boolean");
        assertThatThrownBy(() -> eval("steps.extract.results.mode > 3")).hasMessageContaining("compare");
        assertThatThrownBy(() -> WorkflowCondition.parse("steps.elsewhere.status == 'x'").evaluate(OUTCOMES))
                .hasMessageContaining("not finished");
    }

    @Test
    @DisplayName("closed grammar: everything else is refused at parsing (no call, no free variable)")
    void closedGrammar() {
        for (String refused : new String[]{
                "", "steps.a", "steps.a.state == 'x'", "steps.a.results", "Runtime.getRuntime().exec('id')",
                "T(java.lang.Runtime).getRuntime()", "steps.a.status = 'x'", "steps.a.status == 'x", "(true",
                "true true", "steps.a.status == 'x' ; true", "${env.HOME}", "1.2.3 == 1", "x".repeat(WorkflowCondition.MAX_LENGTH + 1),
                "(".repeat(40) + "true" + ")".repeat(40)}) {
            assertThatThrownBy(() -> WorkflowCondition.parse(refused)).as(refused).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("results / outputs (2026-11-05): the results of the step's own run; required, an absent read fails; the reason says what was read")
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
        assertThatThrownBy(() -> WorkflowCondition.parse("results.absent == null").evaluate(context))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("results.absent is absent");
        assertThat(WorkflowCondition.parse("results.absent == null").evaluate(new WorkflowCondition.Context(OUTCOMES,
                Map.of("results", results)))).as("outside a success condition: absent = null, as elsewhere").isTrue();
        assertThatThrownBy(() -> WorkflowCondition.parse("results == 1")).hasMessageContaining("a key is expected");
        assertThat(WorkflowCondition.parse("results.x > 0 && outputs.y").roots()).containsExactly("results", "outputs");
    }
}
