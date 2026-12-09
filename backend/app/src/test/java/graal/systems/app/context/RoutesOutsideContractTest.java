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
 * Le pendant d'{@link OpenApiContractCoverageTest} : les routes que graal-api SERT et que le contrat
 * ne décrit pas. Constaté le 2026-10-02 : {@code POST /quotas} et {@code DELETE /quotas/{id}},
 * absents de {@code merged.yaml}, ne vérifiaient aucun droit — tout utilisateur d'un locataire
 * relevait son propre quota. Une route hors contrat n'est relue par personne : ni la console, ni le
 * client généré, ni les tests de contrat ne la voient.
 *
 * <p>Les routes hors contrat sont figées dans {@value #INVENTORY}, liste qui NE PEUT QUE BAISSER : une
 * nouvelle route hors contrat fait échouer le test (la décrire au contrat, ou la retirer) ; une route
 * retirée ou entrée au contrat aussi, tant qu'elle reste listée ({@code ROUTES_HORS_CONTRAT_UPDATE=true}
 * ne sait que retirer des lignes).</p>
 *
 * <p>Ne voit que les {@link RouterFunction} (pas les filtres de proxy, ni l'actuator, ni les
 * websockets), et compare méthode + chemin, variables de chemin anonymisées.</p>
 */
class RoutesOutsideContractTest extends FullContextTest {

    static final String INVENTORY = "src/test/resources/contract/routes-hors-contrat.txt";

    private static final boolean UPDATE = Boolean.parseBoolean(System.getenv("ROUTES_HORS_CONTRAT_UPDATE"));

    private static final String HEADER = """
            # Routes que graal-api sert et que merged.yaml ne decrit pas (RouterFunction seulement).
            # Figees par RoutesOutsideContractTest (module app). Cette liste NE PEUT QUE BAISSER :
            #   - une nouvelle route hors contrat fait echouer le test : la decrire au contrat, ou la retirer ;
            #   - une route retiree ou entree au contrat doit etre retiree d'ici (ROUTES_HORS_CONTRAT_UPDATE=true).
            # Une ligne = METHODE chemin, variables de chemin ecrites {}.
            """;

    @Test
    @DisplayName("aucune nouvelle route hors contrat ; l'inventaire des routes hors contrat ne peut que baisser")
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
        System.out.printf("RoutesOutsideContractTest : %d routes hors contrat%n", outside.size());

        if (UPDATE && appeared.isEmpty()) {
            Files.writeString(Path.of(INVENTORY), HEADER + String.join("\n", outside) + "\n", StandardCharsets.UTF_8);
            return;
        }
        if (!appeared.isEmpty() || !gone.isEmpty()) {
            fail(String.format("L'inventaire des routes hors contrat a change (%s).%n"
                            + "NOUVELLES ROUTES HORS CONTRAT (%d) — les decrire au contrat ou les retirer :%n  %s%n"
                            + "RETIREES OU ENTREES AU CONTRAT (%d) — retirer leur ligne (ROUTES_HORS_CONTRAT_UPDATE=true) :%n  %s%n",
                    INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    static String normalize(String path) {
        String p = path.replaceAll("\\{[^}/]+}", "{}").replaceAll("/+", "/");
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }

    /** {@code METHODE chemin} de chaque route du routeur, préfixes des {@code .path(...)} et {@code .nest(...)} compris. */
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
