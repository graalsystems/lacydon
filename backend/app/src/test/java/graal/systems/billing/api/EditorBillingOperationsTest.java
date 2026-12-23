package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import graal.systems.billing.BillingMode;
import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The list of operations turned off in {@code self-hosted} (ADR 0089): each is in the contract, and only those are. */
class EditorBillingOperationsTest {

    @Test
    @DisplayName("each disabled operation is a contract operation (same identifier, same method, same path)")
    void everyCutOperationIsInTheContract() {
        Set<String> contract = ContractOperations.load().stream()
                .map(o -> o.operationId() + " " + o.method() + " " + o.path())
                .collect(Collectors.toSet());
        for (EditorBillingOperations.Operation operation : EditorBillingOperations.CUT) {
            assertThat(contract).as("per contract").contains(operation.operationId() + " " + operation.method() + " " + operation.path());
        }
        assertThat(EditorBillingOperations.CUT.stream().map(EditorBillingOperations.Operation::operationId).distinct().count())
                .isEqualTo(EditorBillingOperations.CUT.size());
    }

    @Test
    @DisplayName("the reads and the price list are not in the list; the writes of invoices, payments and Stripe are")
    void whatIsCutAndWhatIsNot() {
        assertThat(cut(HttpMethod.POST, "/api/v1/invoices")).isTrue();
        assertThat(cut(HttpMethod.DELETE, "/api/v1/invoices/GS1")).isTrue();
        assertThat(cut(HttpMethod.POST, "/api/v1/invoices/GS1/credit-notes")).isTrue();
        assertThat(cut(HttpMethod.GET, "/api/v1/stripe/public-key")).isTrue();
        for (String read : List.of("/api/v1/invoices", "/api/v1/invoices/GS1", "/api/v1/costs", "/api/v1/costs/projects",
                "/api/v1/usages", "/api/v1/prices", "/api/v1/transactions", "/api/v1/paymentmethods", "/api/v1/subscriptions")) {
            assertThat(cut(HttpMethod.GET, read)).as("GET " + read).isFalse();
        }
        assertThat(cut(HttpMethod.POST, "/api/v1/prices")).isFalse();
        assertThat(cut(HttpMethod.PATCH, "/api/v1/prices/p1")).isFalse();
        assertThat(cut(HttpMethod.DELETE, "/api/v1/prices/p1")).isFalse();
        assertThat(cut(HttpMethod.POST, "/api/v1/catalog")).isFalse();
        assertThat(cut(HttpMethod.POST, "/api/v1/usages")).isFalse();
        assertThat(cut(HttpMethod.POST, "/api/v1/estimations")).isFalse();
        assertThat(cut(HttpMethod.POST, "/api/v1/subscriptions")).isFalse();
    }

    @Test
    @DisplayName("the filter: 501 feature_disabled in self-hosted, the route served in saas")
    void theFilter() {
        HandlerFunction<ServerResponse> handler = request -> ServerResponse.ok().build();
        StepVerifier.create(EditorBillingOperations.filter(BillingMode.SELF_HOSTED).filter(request(HttpMethod.POST, "/api/v1/invoices"), handler))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(FeatureDisabledException.class)
                        .hasMessageContaining(EditorBillingOperations.FEATURE))
                .verify();
        StepVerifier.create(EditorBillingOperations.filter(BillingMode.SAAS).filter(request(HttpMethod.POST, "/api/v1/invoices"), handler)
                        .map(r -> r.statusCode().value()))
                .expectNext(200).verifyComplete();
        StepVerifier.create(EditorBillingOperations.filter(BillingMode.SELF_HOSTED).filter(request(HttpMethod.GET, "/api/v1/costs"), handler)
                        .map(r -> r.statusCode().value()))
                .expectNext(200).verifyComplete();
    }

    private static boolean cut(HttpMethod method, String path) {
        return EditorBillingOperations.find(method, PathContainer.parsePath(path)).isPresent();
    }

    private static ServerRequest request(HttpMethod method, String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, path));
        return ServerRequest.create(exchange, List.of());
    }
}
