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
    @DisplayName("at launch: defaults applied, values checked, undeclared parameters accepted")
    void apply() {
        assertThat(WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "extra=1", "limit=10")))
                .containsExactly("since=2026-11-01", "extra=1", "limit=10", "mode=delta", "regions=[\"eu\"]");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of())).hasMessageContaining("parameter 'since' is required");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=yesterday"))).hasMessageContaining("of type date");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "mode=partial"))).hasMessageContaining("allowed value");
        assertThatThrownBy(() -> WorkflowInputs.apply(INPUTS, List.of("since=2026-11-01", "limit=ten"))).hasMessageContaining("of type number");
        assertThat(WorkflowInputs.apply(null, List.of("a=1"))).containsExactly("a=1");
    }

    @Test
    @DisplayName("at write time: names, duplicates, types, conforming defaults")
    void check() {
        WorkflowInputs.check(INPUTS);
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("1x", null, null, false)))).hasMessageContaining("invalid");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", null, null, false), input("a", null, null, false)))).hasMessageContaining("twice");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", "float", null, false)))).hasMessageContaining("unknown");
        assertThatThrownBy(() -> WorkflowInputs.check(List.of(input("a", "boolean", "yes", false)))).hasMessageContaining("of type boolean");
    }
}
