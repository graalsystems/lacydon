// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.context;

import graal.systems.app.errors.InternalErrorWebExceptionHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.web.server.WebExceptionHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Il y avait HUIT {@code InternalErrorWebExceptionHandler}, un par module REST, tous en
 * {@code @Order(-2)} : un seul servait, sans qu'on sache lequel, et corriger l'un ne corrigeait rien
 * (dette 13, 2026-10-02). Dans le vrai contexte : un seul, et deux gestionnaires d'erreurs de
 * l'application ne partagent jamais un ordre.
 */
class SingleInternalErrorHandlerTest extends FullContextTest {

    @Test
    @DisplayName("un seul InternalErrorWebExceptionHandler, et aucun ordre partagé entre gestionnaires d'erreurs de graal")
    void oneHandlerPerOrder() {
        Map<String, WebExceptionHandler> handlers = this.context.getBeansOfType(WebExceptionHandler.class);
        assertThat(handlers.values()).filteredOn(InternalErrorWebExceptionHandler.class::isInstance).hasSize(1);

        Map<Integer, List<String>> byOrder = new TreeMap<>();
        handlers.values().stream()
                .filter(h -> h.getClass().getName().startsWith("graal."))
                .forEach(h -> byOrder.computeIfAbsent(OrderUtils.getOrder(h.getClass(), Integer.MAX_VALUE), o -> new ArrayList<>())
                        .add(h.getClass().getName()));
        assertThat(byOrder.values()).as("gestionnaires par ordre : %s", byOrder).allSatisfy(names -> assertThat(names).hasSize(1));
    }
}
