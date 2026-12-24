package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.function.server.support.RouterFunctionMapping;
import org.springframework.web.server.NotAcceptableStatusException;
import org.springframework.web.server.UnsupportedMediaTypeStatusException;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * The <strong>contract fallback</strong>: every operation of {@code merged.yaml} that no router
 * serves answers <strong>501 {@code feature_disabled}</strong>, never 404 or 405.
 *
 * <h2>The problem</h2>
 * <p>Rule 2 of {@code CLAUDE.md} promises that a switched-off feature answers 501. It was only honored
 * for ports without an adapter ({@link DisabledAdapters}): a contract operation that
 * <em>no</em> {@code RouterFunction} declares — or whose REST module is switched off by its
 * flag {@code graal.<service>.rest-api.enabled} — fell into WebFlux's generic 404
 * (the 2026-09-27 review counted at least 53 out of 342, §7). A 404 says "this resource
 * does not exist": the client generated from the contract treats it as a business error.</p>
 *
 * <h2>The mechanism</h2>
 * <p>A separate {@link RouterFunctionMapping}, which knows ONLY the contract operations, and
 * which comes after the application's routers (WebFlux {@code RouterFunctionMapping}, order
 * {@code -1}) and the annotated controllers (order {@code 0}), but before static resources
 * ({@code LOWEST_PRECEDENCE - 1}, which would return their own 404). It therefore only takes over when
 * no router has answered: adding a router to an operation silences it without touching
 * anything here.</p>
 *
 * <p>It is NOT a {@code RouterFunction} bean: WebFlux's mapping composes all the beans of
 * that type in an order that would not guarantee that the fallback comes last.</p>
 *
 * <p>What it does not cover, on purpose: a path outside the contract stays a 404 (it does not exist), and
 * the security chain comes BEFORE it (a request without a token stays a 401). The inventory of
 * operations that end up here with the default flags is frozen by
 * {@code OpenApiContractCoverageTest} (module {@code app}): it can only go down.</p>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class ContractFallbackRouting {

    /** After the routers (-1) and the controllers (0); before the static resources. */
    public static final int ORDER = 10;

    @Bean
    public ContractFallbackHandlerMapping contractFallbackHandlerMapping(ServerCodecConfigurer codecs) {
        List<ContractOperations.Operation> operations = ContractOperations.load();
        ContractFallbackHandlerMapping mapping = new ContractFallbackHandlerMapping(routes(operations), operations);
        mapping.setOrder(ORDER);
        mapping.setMessageReaders(codecs.getReaders());
        log.info("Contract fallback: {} operations of {} answer 501 feature_disabled if no router serves them",
                operations.size(), ContractOperations.RESOURCE);
        return mapping;
    }

    static RouterFunction<ServerResponse> routes(List<ContractOperations.Operation> operations) {
        RouterFunctions.Builder builder = RouterFunctions.route();
        for (ContractOperations.Operation operation : operations) {
            builder.route(RequestPredicates.method(operation.method())
                            .and(RequestPredicates.path(operation.route()))
                            .and(operation.queryPredicate()),
                    request -> {
                        // A body of a type the contract does not declare: 415, not "feature switched off"
                        // (prod, 2026-10-30: `PATCH …/experiments/{e}/runs/{r}` with `application/json`
                        // instead of `application/json-patch+json` returned 501 `updateExperimentRun`).
                        if (!operation.acceptsBody(request.headers().contentType())) {
                            return Mono.error(new UnsupportedMediaTypeStatusException(request.headers().contentType().orElse(null),
                                    operation.requestContentTypes(), operation.method()));
                        }
                        return operation.accepts(request.headers().accept())
                                ? Mono.error(new FeatureDisabledException(operation.operationId()))
                                // No router serves a type that the contract does not offer: 406, not
                                // "feature switched off" (Accept `instancetype+json` instead of
                                // `instance-type+json` returned 501, dev, 2026-10-23).
                                : Mono.error(new NotAcceptableStatusException(operation.responseContentTypes()));
                    });
        }
        return builder.build();
    }

    /** A separate type, so that tests can tell the fallback from the application's routers. */
    public static final class ContractFallbackHandlerMapping extends RouterFunctionMapping {

        private final List<ContractOperations.Operation> operations;

        ContractFallbackHandlerMapping(RouterFunction<?> routerFunction, List<ContractOperations.Operation> operations) {
            super(routerFunction);
            this.operations = operations;
        }

        public List<ContractOperations.Operation> getOperations() {
            return this.operations;
        }
    }
}
