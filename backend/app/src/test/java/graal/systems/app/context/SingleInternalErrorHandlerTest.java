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
 * There were EIGHT {@code InternalErrorWebExceptionHandler}, one per REST module, all with
 * {@code @Order(-2)}: only one served, without knowing which, and fixing one fixed nothing
 * (debt 13, 2026-10-02). In the real context: only one, and two error handlers of
 * the application never share an order.
 */
class SingleInternalErrorHandlerTest extends FullContextTest {

    @Test
    @DisplayName("a single InternalErrorWebExceptionHandler, and no order shared between graal error handlers")
    void oneHandlerPerOrder() {
        Map<String, WebExceptionHandler> handlers = this.context.getBeansOfType(WebExceptionHandler.class);
        assertThat(handlers.values()).filteredOn(InternalErrorWebExceptionHandler.class::isInstance).hasSize(1);

        Map<Integer, List<String>> byOrder = new TreeMap<>();
        handlers.values().stream()
                .filter(h -> h.getClass().getName().startsWith("graal."))
                .forEach(h -> byOrder.computeIfAbsent(OrderUtils.getOrder(h.getClass(), Integer.MAX_VALUE), o -> new ArrayList<>())
                        .add(h.getClass().getName()));
        assertThat(byOrder.values()).as("handlers by order: %s", byOrder).allSatisfy(names -> assertThat(names).hasSize(1));
    }
}
