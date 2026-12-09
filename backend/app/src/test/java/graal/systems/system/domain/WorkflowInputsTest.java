// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.WorkflowInput;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowInputsTest {

    private static WorkflowInput input(String name, String type, String defaultValue, boolean required, String... allowed) {
        WorkflowInput input = new WorkflowInput();
        input.setName(name);
        input.setType(type);
        input.setDefaultValue(defaultValue);
        input.setRequired(required);
        input.setAllowed(allowed.length == 0 ? null : List.of(allowed));
        return input;
    }

    private static final List<WorkflowInput> INPUTS = List.of(
            input("mode", "string", "delta", false, "delta", "full"),
            input("limit", "number", null, false),
            input("since", "date", null, true),
            input("regions", "json", "[\"eu\"]", false));

    @Test
    @DisplayName("au lancement : défauts posés, valeurs vérifiées, paramètres non déclarés acceptés")
    void apply() {
        assertThat(WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "extra=1", "limit=10")))
                .containsExactly("since=2026-11-01", "extra=1", "limit=10", "mode=delta", "regions=[\"eu\"]");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of())).hasMessageContaining("« since » est obligatoire");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=hier"))).hasMessageContaining("de type date");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "mode=partial"))).hasMessageContaining("valeur permise");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "limit=dix"))).hasMessageContaining("de type number");
        assertThat(WorkflowInputs.apply(null, List.of("a=1"))).containsExactly("a=1");
    }

    @Test
    @DisplayName("à l'écriture : noms, doublons, types, défauts conformes")
    void check() {
        WorkflowInputs.check(INPUTS);
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("1x", null, null, false)))).hasMessageContaining("invalide");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", null, null, false), input("a", null, null, false)))).hasMessageContaining("deux fois");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", "float", null, false)))).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", "boolean", "oui", false)))).hasMessageContaining("de type boolean");
    }
}
