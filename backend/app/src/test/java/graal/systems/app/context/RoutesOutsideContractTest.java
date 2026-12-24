package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.reactive.function.server.HandlerFunction;
import org.springframework.web.reactive.function.server.RequestPredicate;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.fail;

/**
 * The counterpart of {@link OpenApiContractCoverageTest}: the routes that graal-api SERVES and that the contract
 * does not describe. Observed on 2026-10-02: {@code POST /quotas} and {@code DELETE /quotas/{id}},
 * absent from {@code merged.yaml}, checked no permission — any user of a tenant
 * raised their own quota. A route outside the contract is reviewed by nobody: neither the console, nor the
 * generated client, nor the contract tests see it.
 *
 * <p>The routes outside the contract are frozen in {@value #INVENTORY}, a list that CAN ONLY GO DOWN: a
 * new route outside the contract makes the test fail (describe it in the contract, or remove it); a route
 * removed or entered into the contract too, as long as it remains listed ({@code ROUTES_OUTSIDE_CONTRACT_UPDATE=true}
 * only knows how to remove lines).</p>
 *
 * <p>Only sees {@link RouterFunction}s (not the proxy filters, nor the actuator, nor the
 * websockets), and compares method + path, path variables anonymized.</p>
 */
class RoutesOutsideContractTest extends FullContextTest {

    static final String INVENTORY = "src/test/resources/contract/routes-outside-contract.txt";

    private static final boolean UPDATE = Boolean.parseBoolean(System.getenv("ROUTES_OUTSIDE_CONTRACT_UPDATE"));

    private static final String HEADER = """
            # Routes that graal-api serves and that merged.yaml does not describe (RouterFunction only).
            # Pinned by RoutesOutsideContractTest (app module). This list CAN ONLY SHRINK:
            #   - a new route outside the contract makes the test fail: describe it in the contract, or remove it;
            #   - a route removed or added to the contract must be removed from here (ROUTES_OUTSIDE_CONTRACT_UPDATE=true).
            # One line = METHOD path, path variables written {}.
            """;

    @Test
    @DisplayName("no new route outside the contract; the inventory of routes outside the contract can only shrink")
    void noNewRouteOutsideTheContract() throws IOException {
        TreeSet<String> contract = new TreeSet<>();
        for (ContractOperations.Operation operation : ContractOperations.load()) {
            contract.add(operation.method().name() + " " + normalize(operation.route()));
        }
        TreeSet<String> outside = new TreeSet<>();
        for (RouterFunction<?> router : this.context.getBeansOfType(RouterFunction.class).values()) {
            for (String route : routes(router)) {
                String path = route.substring(route.indexOf(' ') + 1);
                boolean described = route.startsWith("ANY ")
                        ? contract.stream().anyMatch(c -> c.endsWith(" " + path))
                        : contract.contains(route);
                if (!described) {
                    outside.add(route);
                }
            }
        }

        TreeSet<String> expected = readInventory();
        TreeSet<String> appeared = new TreeSet<>(outside);
        appeared.removeAll(expected);
        TreeSet<String> gone = new TreeSet<>(expected);
        gone.removeAll(outside);
        System.out.printf("RoutesOutsideContractTest: %d routes outside the contract%n", outside.size());

        if (UPDATE && appeared.isEmpty()) {
            Files.writeString(Path.of(INVENTORY), HEADER + String.join("\n", outside) + "\n", StandardCharsets.UTF_8);
            return;
        }
        if (!appeared.isEmpty() || !gone.isEmpty()) {
            fail(String.format("The inventory of routes outside the contract has changed (%s).%n"
                            + "NEW ROUTES OUTSIDE THE CONTRACT (%d) — describe them in the contract or remove them:%n  %s%n"
                            + "REMOVED OR ADDED TO THE CONTRACT (%d) — remove their line (ROUTES_OUTSIDE_CONTRACT_UPDATE=true):%n  %s%n",
                    INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    static String normalize(String path) {
        String p = path.replaceAll("\\{[^}/]+}", "{}").replaceAll("/+", "/");
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }

    /** {@code METHOD path} of each router route, prefixes of {@code .path(...)} and {@code .nest(...)} included. */
    static List<String> routes(RouterFunction<?> router) {
        List<String> routes = new ArrayList<>();
        Deque<String> prefixes = new ArrayDeque<>();
        router.accept(new RouterFunctions.Visitor() {
            @Override
            public void startNested(RequestPredicate predicate) {
                prefixes.push(describe(predicate).path);
            }

            @Override
            public void endNested(RequestPredicate predicate) {
                prefixes.pop();
            }

            @Override
            public void route(RequestPredicate predicate, HandlerFunction<?> handlerFunction) {
                Description d = describe(predicate);
                StringBuilder path = new StringBuilder();
                prefixes.descendingIterator().forEachRemaining(path::append);
                path.append(d.path);
                String normalized = normalize(path.toString());
                if (d.methods.isEmpty()) {
                    routes.add("ANY " + normalized);
                } else {
                    d.methods.forEach(m -> routes.add(m + " " + normalized));
                }
            }

            @Override
            public void resources(Function<ServerRequest, reactor.core.publisher.Mono<org.springframework.core.io.Resource>> lookupFunction) {
            }

            @Override
            public void attributes(Map<String, Object> attributes) {
            }

            @Override
            public void unknown(RouterFunction<?> routerFunction) {
            }
        });
        return routes;
    }

    private static final class Description {
        String path = "";
        final TreeSet<String> methods = new TreeSet<>();
    }

    private static Description describe(RequestPredicate predicate) {
        Description d = new Description();
        predicate.accept(new RequestPredicates.Visitor() {
            @Override
            public void method(Set<HttpMethod> methods) {
                methods.forEach(m -> d.methods.add(m.name()));
            }

            @Override
            public void path(String pattern) {
                d.path = d.path + pattern;
            }

            @Override
            public void pathExtension(String extension) {
            }

            @Override
            public void header(String name, String value) {
            }

            @Override
            public void queryParam(String name, String value) {
            }

            @Override
            public void version(String version) {
            }

            @Override
            public void startAnd() {
            }

            @Override
            public void and() {
            }

            @Override
            public void endAnd() {
            }

            @Override
            public void startOr() {
            }

            @Override
            public void or() {
            }

            @Override
            public void endOr() {
            }

            @Override
            public void startNegate() {
            }

            @Override
            public void endNegate() {
            }

            @Override
            public void unknown(RequestPredicate predicate) {
            }
        });
        return d;
    }

    private static TreeSet<String> readInventory() throws IOException {
        Path file = Path.of(INVENTORY);
        if (!Files.exists(file)) {
            return new TreeSet<>();
        }
        return new TreeSet<>(Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .toList());
    }
}
