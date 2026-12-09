// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.domain.WorkflowCondition.Context;
import graal.systems.system.domain.WorkflowCondition.Outcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowTemplateTest {

    private static final Context CONTEXT = new Context(
            Map.of("extract", new Outcome("succeeded", Map.of("rows", 42, "files", List.of("a.parquet", "b c.parquet"),
                    "meta", Map.of("ok", true)), null)),
            Map.of("params", Map.of("region", "eu"), "item", Map.of("name", "x"), "item_index", BigDecimal.ONE,
                    "run", Map.of("id", "wr-1")));

    private static String render(String template) {
        return WorkflowTemplate.parse(template).render(CONTEXT);
    }

    @Test
    @DisplayName("rendu : texte, nombres, listes en JSON, null vide, filtres")
    void rendering() {
        assertThat(render("rows={{ steps.extract.outputs.rows }} in {{params.region}}")).isEqualTo("rows=42 in eu");
        assertThat(render("{{ steps.extract.outputs.files[1] }}")).isEqualTo("b c.parquet");
        assertThat(render("{{ steps.extract.outputs.files }}")).isEqualTo("[\"a.parquet\",\"b c.parquet\"]");
        assertThat(render("{{ steps.extract.outputs.meta | json }}")).isEqualTo("{\"ok\":true}");
        assertThat(render("[{{ steps.extract.outputs.absent }}]")).isEqualTo("[]");
        assertThat(render("{{ params.absent | default('full') }}")).isEqualTo("full");
        assertThat(render("/{{ steps.extract.outputs.files[1] | urlencode }}")).isEqualTo("/b+c.parquet");
        assertThat(render("{{ item.name }}#{{ item_index }} {{ run.id }} n={{ len(steps.extract.outputs.files) }}")).isEqualTo("x#1 wr-1 n=2");
        assertThat(render("no placeholder")).isEqualTo("no placeholder");
    }

    @Test
    @DisplayName("un seul {{ }} garde la valeur typée ; références et racines collectées")
    void typedValueAndReferences() {
        assertThat(WorkflowTemplate.parse("  {{ steps.extract.outputs.files }} ").value(CONTEXT)).isEqualTo(List.of("a.parquet", "b c.parquet"));
        assertThat(WorkflowTemplate.parse("n={{ steps.extract.outputs.rows }}").value(CONTEXT)).isEqualTo("n=42");
        WorkflowTemplate template = WorkflowTemplate.parse("{{ steps.a.outputs.x }} {{ steps['b c'].status }} {{ item }}");
        assertThat(template.references()).containsExactly("a", "b c");
        assertThat(template.roots()).containsExactly("item");
    }

    @Test
    @DisplayName("grammaire fermée : aucun code, aucun nom libre, gabarit mal fermé refusé")
    void closedGrammar() {
        for (String refused : new String[]{"{{ Runtime.getRuntime() }}", "{{ env.HOME }}", "{{ steps.a.outputs.x", "{{ 1 == 1 }}",
                "{{ params }}", "{{ params.x | upper }}", "{{ params.x | default(x) }}", "{{ steps.a.status || true }}"}) {
            assertThatThrownBy(() -> WorkflowTemplate.parse(refused)).as(refused).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    @DisplayName("conditions étendues : params, outputs entier, item, len, réponse HTTP")
    void extendedConditions() {
        assertThat(WorkflowCondition.parse("params.region == 'eu' && len(steps.extract.outputs) == 3").evaluate(CONTEXT)).isTrue();
        assertThat(WorkflowCondition.parse("steps.extract.outputs.files[0] == 'a.parquet'").evaluate(CONTEXT)).isTrue();
        assertThat(WorkflowCondition.parse("item.name == 'x' && item_index == 1").evaluate(CONTEXT)).isTrue();
        Context http = new Context(Map.of(), Map.of("response", Map.of("status", BigDecimal.valueOf(200), "body", Map.of("state", "done"))));
        assertThat(WorkflowCondition.parse("response.status == 200 && response.body.state == 'done'").evaluate(http)).isTrue();
        assertThatThrownBy(() -> WorkflowCondition.parse("len(true) > 0").evaluate(CONTEXT)).hasMessageContaining("len()");
    }
}
