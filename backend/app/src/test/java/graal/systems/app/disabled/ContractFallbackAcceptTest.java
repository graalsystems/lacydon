// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.disabled;

import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.NotAcceptableStatusException;
import org.springframework.web.server.UnsupportedMediaTypeStatusException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-23 (dev) : {@code GET /instance-types} avec {@code Accept: …instancetype+json} (au lieu de
 * {@code …instance-type+json}) tombait dans le repli et rendait 501 {@code feature_disabled}, comme une
 * fonction coupee. Un type que le contrat n'offre pas rend desormais 406.
 */
class ContractFallbackAcceptTest {

    private static final String SERVED = "application/vnd.graal.systems.v1.instance-type+json";

    private static RouterFunction<ServerResponse> router() {
        Map<String, Object> contract = Map.of("paths", Map.of("/instance-types", Map.of("get", Map.of(
                "operationId", "findInstanceTypes",
                "responses", Map.of(
                        "200", Map.of("content", Map.of(SERVED, Map.of())),
                        "403", Map.of("content", Map.of("application/vnd.graal.systems.v1.error+json", Map.of())))))));
        return ContractFallbackRouting.routes(ContractOperations.parse(contract));
    }

    private static Mono<ServerResponse> call(String... accept) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/api/v1/instance-types");
        if (accept.length > 0) {
            request.header("Accept", String.join(", ", accept));
        }
        ServerRequest built = ServerRequest.create(MockServerWebExchange.from(request),
                HandlerStrategies.withDefaults().messageReaders());
        HandlerFunction<ServerResponse> handler = router().route(built).block();
        assertThat(handler).as("le repli connait l'operation").isNotNull();
        return handler.handle(built);
    }

    @Test
    @DisplayName("seuls les types des reponses 2xx sont retenus")
    void onlySuccessTypes() {
        Map<String, Object> contract = Map.of("paths", Map.of("/x", Map.of("get", Map.of("operationId", "x",
                "responses", Map.of("200", Map.of("content", Map.of(SERVED, Map.of())),
                        "403", Map.of("content", Map.of("application/vnd.graal.systems.v1.error+json", Map.of())))))));
        assertThat(ContractOperations.parse(contract).getFirst().responseContentTypes())
                .containsExactly(MediaType.parseMediaType(SERVED));
    }

    @Test
    @DisplayName("Accept admis (type du contrat, */* ou absent) : 501 feature_disabled")
    void acceptedTypeStays501() {
        StepVerifier.create(call(SERVED)).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(call("*/*")).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(call()).expectError(FeatureDisabledException.class).verify();
    }

    @Test
    @DisplayName("Accept d'un type que le contrat n'offre pas : 406, pas 501")
    void unknownTypeIs406() {
        StepVerifier.create(call("application/vnd.graal.systems.v1.instancetype+json"))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(NotAcceptableStatusException.class);
                    assertThat(((NotAcceptableStatusException) e).getSupportedMediaTypes())
                            .isEqualTo(List.of(MediaType.parseMediaType(SERVED)));
                })
                .verify();
    }

    private static final String PATCH = "application/json-patch+json;charset=UTF-8";

    private static Mono<ServerResponse> patchRun(String contentType) {
        Map<String, Object> contract = Map.of("paths", Map.of("/projects/{projectId}/experiments/{experimentId}/runs/{runId}",
                Map.of("patch", Map.of(
                        "operationId", "updateExperimentRun",
                        "requestBody", Map.of("content", Map.of(PATCH, Map.of())),
                        "responses", Map.of("200", Map.of("content", Map.of("application/vnd.graal.systems.v1.experimentrun+json", Map.of())))))));
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.method(HttpMethod.PATCH, "/api/v1/projects/p/experiments/6/runs/r");
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        ServerRequest built = ServerRequest.create(MockServerWebExchange.from(request), HandlerStrategies.withDefaults().messageReaders());
        HandlerFunction<ServerResponse> handler = ContractFallbackRouting.routes(ContractOperations.parse(contract)).route(built).block();
        assertThat(handler).as("le repli connait l'operation").isNotNull();
        return handler.handle(built);
    }

    @Test
    @DisplayName("prod 2026-10-30 : corps d'un type que le contrat ne declare pas (PATCH en application/json) : 415, pas 501")
    void undeclaredBodyTypeIs415() {
        StepVerifier.create(patchRun("application/json"))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(UnsupportedMediaTypeStatusException.class);
                    UnsupportedMediaTypeStatusException refused = (UnsupportedMediaTypeStatusException) e;
                    assertThat(refused.getStatusCode().value()).isEqualTo(415);
                    assertThat(refused.getSupportedMediaTypes()).containsExactly(MediaType.parseMediaType(PATCH));
                    // PATCH : l'en-tete Accept-Patch dit au client le type attendu.
                    assertThat(refused.getHeaders().getFirst("Accept-Patch")).contains("application/json-patch+json");
                })
                .verify();
    }

    @Test
    @DisplayName("corps du type declare, ou sans Content-Type : le repli reste 501 feature_disabled")
    void declaredBodyTypeStays501() {
        StepVerifier.create(patchRun("application/json-patch+json")).expectError(FeatureDisabledException.class).verify();
        StepVerifier.create(patchRun(null)).expectError(FeatureDisabledException.class).verify();
    }
}
