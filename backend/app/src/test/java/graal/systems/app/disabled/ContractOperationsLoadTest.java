package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code merged.yaml} is only parsed once per process (startup workstream, 2026-11-03):
 * {@code AuditRoutes} and {@code ContractFallbackRouting} each read it, ~390 ms of the {@code main}
 * thread for the second read.
 */
class ContractOperationsLoadTest {

    @Test
    @DisplayName("two reads return the SAME list, non-empty and immutable")
    void theContractIsReadOnce() {
        List<ContractOperations.Operation> first = ContractOperations.load();
        List<ContractOperations.Operation> second = ContractOperations.load();

        assertThat(second).isSameAs(first);
        assertThat(first).isNotEmpty();
        assertThatThrownBy(() -> first.add(first.get(0))).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> first.get(0).responseContentTypes().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
