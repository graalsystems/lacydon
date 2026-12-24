package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractFallbackRouting.ContractFallbackHandlerMapping;
import graal.systems.app.disabled.ContractOperations;
import graal.systems.app.disabled.ContractOperations.Operation;
import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.resource.ResourceWebHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * The <strong>360 operations</strong> of {@code merged.yaml} (352 before the eight routes of debt 52, 349 before group membership, 348 before {@code queryDataWarehouse}, 347 before {@code findAuditActions}, 346 before {@code rotateIdentitySecret}, 342 before the addition of {@code /data} at
 * C7) end up at a handler or at a 501
 * {@code feature_disabled} — <strong>never at a 404 or a 405</strong> (rule 2 of
 * {@code CLAUDE.md}). Workstream C7 of the 2026-09-27 review; replaces the router inventory
 * script of its §7, which only gave a lower bound (53).
 *
 * <h2>How</h2>
 * <p>In the real context ({@link FullContextTest}), each operation is presented to each
 * {@link HandlerMapping} of the application, in WebFlux order, as the console would
 * present it: contract path under {@code /api/v1}, path parameters filled, query
 * discriminant set, contract {@code Content-Type}, {@code Accept: *}{@code /*} (the console sets
 * no other). The first to answer wins, as in production:</p>
 * <ul>
 *   <li>a router of the application: the operation is served;</li>
 *   <li>the contract fallback ({@code ContractFallbackRouting}): it answers 501 — then verified
 *       by a real HTTP request, token included;</li>
 *   <li>nobody, or the static resource handler: that is a 404 (or a 405) — failure.</li>
 * </ul>
 *
 * <h2>The inventory can only go down</h2>
 * <p>The operations served by the fallback with the default flags are frozen in
 * {@value #INVENTORY}. An operation that LOSES its router makes the test fail (it appears); an
 * operation that GAINS one too, as long as it remains listed: its line is then removed
 * ({@code CONTRACT_COVERAGE_UPDATE=true} only knows how to remove lines, never to add any).</p>
 */
class OpenApiContractCoverageTest extends FullContextTest {

    static final String INVENTORY = "src/test/resources/contract/operations-without-router.txt";
    static final String ACCEPT_INVENTORY = "src/test/resources/contract/accept-refuses.txt";

    private static final String ACCEPT_HEADER = """
            # Operations served by a router, but where a 2xx response type DECLARED by the contract, sent in
            # Accept, does not reach it: a compliant client gets 501 from the fallback. Pinned by OpenApiContractCoverageTest.
            # This list CAN ONLY SHRINK (CONTRACT_COVERAGE_UPDATE=true can only remove lines).
            """;

    private static final boolean UPDATE = Boolean.getBoolean("contract.coverage.update")
            || Boolean.parseBoolean(System.getenv("CONTRACT_COVERAGE_UPDATE"));

    private static final Pattern VARIABLE = Pattern.compile("\\{([^}/]+)}");

    private static final String HEADER = """
            # Operations of merged.yaml that NO graal-api router serves with the default flags:
            # they answer 501 feature_disabled through the contract fallback (ContractFallbackRouting), never 404.
            # Pinned by OpenApiContractCoverageTest (app module). This list CAN ONLY SHRINK:
            #   - an operation that loses its router makes the test fail;
            #   - an operation that gains a router must be removed from here (CONTRACT_COVERAGE_UPDATE=true).
            # One line = one operation, as the contract writes it: METHOD path operationId.
            """;

    @Test
    @DisplayName("each operation of the contract ends at a router or at the 501 fallback, never at a 404 or a 405")
    void everyOperationReachesAHandlerOrTheFallback() throws IOException {
        List<Operation> operations = ContractOperations.load();
        assertThat(operations).as("operations de merged.yaml (ContractStabilityTest: 360)").hasSizeGreaterThanOrEqualTo(360);

        List<HandlerMapping> mappings = new ArrayList<>(this.context.getBeansOfType(HandlerMapping.class).values());
        AnnotationAwareOrderComparator.sort(mappings);
        assertThat(mappings).as("the contract fallback is registered").anyMatch(ContractFallbackHandlerMapping.class::isInstance);

        Map<String, String> outcomes = new TreeMap<>();
        for (Operation operation : operations) {
            outcomes.put(line(operation), route(mappings, operation));
        }

        List<String> unrouted = outcomes.entrySet().stream()
                .filter(e -> e.getValue().equals("none") || e.getValue().startsWith("error"))
                .map(e -> e.getKey() + (e.getValue().equals("none") ? "" : " -> " + e.getValue()))
                .toList();
        TreeSet<String> fallback = new TreeSet<>(outcomes.entrySet().stream().filter(e -> e.getValue().equals("fallback")).map(Map.Entry::getKey).toList());
        long routed = outcomes.values().stream().filter("router"::equals).count();

        System.out.printf("OpenApiContractCoverageTest: %d operations — %d served by a router, %d by the 501 fallback, %d in 404/405%n",
                operations.size(), routed, fallback.size(), unrouted.size());

        assertThat(unrouted).as("contract operations that would answer 404 or 405").isEmpty();

        TreeSet<String> expected = readInventory();
        TreeSet<String> appeared = new TreeSet<>(fallback);
        appeared.removeAll(expected);
        TreeSet<String> gone = new TreeSet<>(expected);
        gone.removeAll(fallback);

        if (UPDATE && appeared.isEmpty()) {
            Files.writeString(Path.of(INVENTORY), HEADER + String.join("\n", fallback) + "\n", StandardCharsets.UTF_8);
            return;
        }
        if (!appeared.isEmpty() || !gone.isEmpty()) {
            fail(String.format("The inventory of operations without a router has changed (%s).%n"
                            + "LOSE THEIR ROUTER (%d) — regression, to be fixed:%n  %s%n"
                            + "HAVE GAINED A ROUTER (%d) — remove their line (CONTRACT_COVERAGE_UPDATE=true):%n  %s%n",
                    INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    @Test
    @DisplayName("each fallback operation answers 501 feature_disabled over HTTP, platform token included")
    void everyFallbackOperationAnswers501() throws IOException {
        Map<String, Operation> bySignature = new TreeMap<>();
        for (Operation operation : ContractOperations.load()) {
            bySignature.put(line(operation), operation);
        }
        TreeSet<String> inventory = readInventory();
        // Empty since the integration of 2026-10-14 (L01, L02): the loop then checks nothing, and it is
        // everyOperationReachesAHandlerOrTheFallback that guards that no operation falls back again.

        String admin = FullContext.platformAdminToken();
        List<String> wrong = new ArrayList<>();
        for (String line : inventory) {
            Operation operation = bySignature.get(line);
            if (operation == null) {
                wrong.add(line + ": absent from merged.yaml");
                continue;
            }
            var request = this.client.method(operation.method()).uri(uri(operation))
                    .header("Authorization", "Bearer " + admin)
                    .header("X-Tenant", "graal-admin")
                    .accept(MediaType.ALL);
            if (operation.requestContentType() != null) {
                request = request.contentType(MediaType.parseMediaType(operation.requestContentType()));
            }
            var result = request.exchange().expectBody(String.class).returnResult();
            String body = result.getResponseBody();
            if (result.getStatus().value() != HttpStatus.NOT_IMPLEMENTED.value()
                    || body == null || !body.contains("\"" + FeatureDisabledException.CODE + "\"")) {
                wrong.add(line + ": " + result.getStatus() + " " + body);
            }
        }
        assertThat(wrong).as("fallback operations that do not answer 501 feature_disabled").isEmpty();
    }

    /**
     * A client that follows the contract sends the {@code Accept} of the declared response, not {@code *}{@code /*}: each
     * 2xx type of the contract must reach the SAME router. Otherwise the compliant request falls to the fallback (501) while
     * the operation is served — found on 2026-11-05 by the live MCP suite: {@code PATCH /workflows/{id}/runs/{id}}
     * declares {@code jobrun+json}, its route only accepted {@code workflowrun+json}, and {@code cancel_workflow_run}
     * answered 501. No deviation on 2026-11-05: a new one makes the test fail ({@value #ACCEPT_INVENTORY}, absent, stays empty).
     */
    @Test
    @DisplayName("each 2xx response type of the contract, sent in Accept, reaches the operation's router")
    void everyDeclaredResponseTypeReachesTheRouter() throws IOException {
        List<HandlerMapping> mappings = new ArrayList<>(this.context.getBeansOfType(HandlerMapping.class).values());
        AnnotationAwareOrderComparator.sort(mappings);
        TreeSet<String> missed = new TreeSet<>();
        for (Operation operation : ContractOperations.load()) {
            if (!"router".equals(route(mappings, operation, MediaType.ALL))) {
                continue;
            }
            for (MediaType type : operation.responseContentTypes()) {
                if (type.isWildcardType() || type.isWildcardSubtype()) {
                    continue;
                }
                String outcome = route(mappings, operation, new MediaType(type.getType(), type.getSubtype()));
                if (!"router".equals(outcome)) {
                    missed.add(line(operation) + " Accept " + type.getType() + "/" + type.getSubtype() + " -> " + outcome);
                }
            }
        }
        Path file = Path.of(ACCEPT_INVENTORY);
        TreeSet<String> expected = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#")).collect(java.util.stream.Collectors.toCollection(TreeSet::new))
                : new TreeSet<>();
        TreeSet<String> appeared = new TreeSet<>(missed);
        appeared.removeAll(expected);
        TreeSet<String> gone = new TreeSet<>(expected);
        gone.removeAll(missed);
        if (UPDATE && appeared.isEmpty()) {
            if (missed.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.writeString(file, ACCEPT_HEADER + String.join("\n", missed) + "\n", StandardCharsets.UTF_8);
            }
            return;
        }
        if (!appeared.isEmpty() || !gone.isEmpty()) {
            fail(String.format("The contract response types refused by their router have changed (%s).%n"
                            + "NEW (%d) — a compliant client would get 501, to be fixed:%n  %s%n"
                            + "FIXED (%d) — remove their line (CONTRACT_COVERAGE_UPDATE=true):%n  %s%n",
                    ACCEPT_INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    // --- tooling -----------------------------------------------------------------------------

    /**
     * Who serves the operation: "router", "fallback", "none" (404 / 405), or "error <type>" if a
     * mapping throws while looking for its handler — a real request would throw likewise: it is not
     * a served operation, and it is not swallowed.
     */
    private static String route(List<HandlerMapping> mappings, Operation operation) {
        return route(mappings, operation, MediaType.ALL);
    }

    private static String route(List<HandlerMapping> mappings, Operation operation, MediaType accept) {
        for (HandlerMapping mapping : mappings) {
            Object handler;
            try {
                handler = mapping.getHandler(exchange(operation, accept)).block();
            } catch (RuntimeException error) {
                return "error " + error.getClass().getSimpleName() + " (" + mapping.getClass().getSimpleName() + "): " + error.getMessage();
            }
            if (handler == null) {
                continue;
            }
            if (handler instanceof ResourceWebHandler) {
                return "none";
            }
            return mapping instanceof ContractFallbackHandlerMapping ? "fallback" : "router";
        }
        return "none";
    }

    private static MockServerWebExchange exchange(Operation operation, MediaType accept) {
        MockServerHttpRequest.BodyBuilder request = MockServerHttpRequest.method(operation.method(), uri(operation))
                .accept(accept);
        if (operation.requestContentType() != null) {
            request.contentType(MediaType.parseMediaType(operation.requestContentType()));
        }
        return MockServerWebExchange.from(request.build());
    }

    /** {@code /api/v1} + path, variables filled, query discriminant set. */
    static String uri(Operation operation) {
        Matcher matcher = VARIABLE.matcher(operation.route());
        StringBuilder path = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(path, "c7-" + matcher.group(1).replaceAll("[^A-Za-z0-9]", "").toLowerCase());
        }
        matcher.appendTail(path);
        List<String> query = new ArrayList<>();
        if (operation.query() != null) {
            String discriminant = operation.query().split("\\|")[0];
            query.add(discriminant.contains("=") ? discriminant : discriminant + "=");
        }
        // The parameters that the contract declares mandatory: a generated client sends them, and
        // some routers require them in their predicate (/verifications, /code?download).
        for (String name : operation.requiredQueryParameters()) {
            query.add(name + "=c7");
        }
        if (!query.isEmpty()) {
            path.append('?').append(String.join("&", query));
        }
        return path.toString();
    }

    static String line(Operation operation) {
        return operation.signature() + " " + operation.operationId();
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
