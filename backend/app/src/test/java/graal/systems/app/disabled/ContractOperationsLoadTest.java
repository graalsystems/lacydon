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
 * {@code merged.yaml} n'est analysé qu'une fois par processus (chantier démarrage, 2026-11-03) :
 * {@code AuditRoutes} et {@code ContractFallbackRouting} le lisaient chacun, ~390 ms de fil
 * {@code main} pour la seconde lecture.
 */
class ContractOperationsLoadTest {

    @Test
    @DisplayName("deux lectures rendent la MÊME liste, non vide et immuable")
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
