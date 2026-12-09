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
 * Les <strong>360 operations</strong> de {@code merged.yaml} (352 avant les huit routes de la dette 52, 349 avant l'appartenance aux groupes, 348 avant {@code queryDataWarehouse}, 347 avant {@code findAuditActions}, 346 avant {@code rotateIdentitySecret}, 342 avant l'ajout de {@code /data} au
 * C7) aboutissent a un handler ou a un 501
 * {@code feature_disabled} — <strong>jamais a un 404 ni a un 405</strong> (regle 2 de
 * {@code CLAUDE.md}). Chantier C7 de la revue du 2026-09-27 ; remplace le script d'inventaire des
 * routeurs de son §7, qui ne donnait qu'une borne basse (53).
 *
 * <h2>Comment</h2>
 * <p>Dans le vrai contexte ({@link FullContextTest}), chaque operation est presentee a chaque
 * {@link HandlerMapping} de l'application, dans l'ordre de WebFlux, comme la console la
 * presenterait : chemin du contrat sous {@code /api/v1}, parametres de chemin remplis, discriminant
 * de requete pose, {@code Content-Type} du contrat, {@code Accept: *}{@code /*} (la console n'en
 * pose pas d'autre). Le premier qui repond l'emporte, comme en production :</p>
 * <ul>
 *   <li>un routeur de l'application : l'operation est servie ;</li>
 *   <li>le repli du contrat ({@code ContractFallbackRouting}) : elle repond 501 — verifie ensuite
 *       par une vraie requete HTTP, jeton compris ;</li>
 *   <li>personne, ou le gestionnaire de ressources statiques : c'est un 404 (ou un 405) — echec.</li>
 * </ul>
 *
 * <h2>L'inventaire ne peut que baisser</h2>
 * <p>Les operations servies par le repli avec les drapeaux par defaut sont figees dans
 * {@value #INVENTORY}. Une operation qui PERD son routeur fait echouer le test (elle apparait) ; une
 * operation qui en GAGNE un aussi, tant qu'elle reste listee : on retire alors sa ligne
 * ({@code CONTRACT_COVERAGE_UPDATE=true} ne sait que retirer des lignes, jamais en ajouter).</p>
 */
class OpenApiContractCoverageTest extends FullContextTest {

    static final String INVENTORY = "src/test/resources/contract/operations-sans-routeur.txt";
    static final String ACCEPT_INVENTORY = "src/test/resources/contract/accept-refuses.txt";

    private static final String ACCEPT_HEADER = """
            # Operations servies par un routeur, mais dont un type de reponse 2xx DECLARE par le contrat, envoye en
            # Accept, ne l'atteint pas : un client conforme recoit 501 du repli. Fige par OpenApiContractCoverageTest.
            # Cette liste NE PEUT QUE BAISSER (CONTRACT_COVERAGE_UPDATE=true ne sait que retirer des lignes).
            """;

    private static final boolean UPDATE = Boolean.getBoolean("contract.coverage.update")
            || Boolean.parseBoolean(System.getenv("CONTRACT_COVERAGE_UPDATE"));

    private static final Pattern VARIABLE = Pattern.compile("\\{([^}/]+)}");

    private static final String HEADER = """
            # Operations de merged.yaml qu'AUCUN routeur de graal-api ne sert avec les drapeaux par defaut :
            # elles repondent 501 feature_disabled par le repli du contrat (ContractFallbackRouting), jamais 404.
            # Fige par OpenApiContractCoverageTest (module app). Cette liste NE PEUT QUE BAISSER :
            #   - une operation qui perd son routeur fait echouer le test ;
            #   - une operation qui gagne un routeur doit etre retiree d'ici (CONTRACT_COVERAGE_UPDATE=true).
            # Une ligne = une operation, telle que le contrat l'ecrit : METHODE chemin operationId.
            """;

    @Test
    @DisplayName("chaque operation du contrat aboutit a un routeur ou au repli 501, jamais a un 404 ni a un 405")
    void everyOperationReachesAHandlerOrTheFallback() throws IOException {
        List<Operation> operations = ContractOperations.load();
        assertThat(operations).as("operations de merged.yaml (ContractStabilityTest : 360)").hasSizeGreaterThanOrEqualTo(360);

        List<HandlerMapping> mappings = new ArrayList<>(this.context.getBeansOfType(HandlerMapping.class).values());
        AnnotationAwareOrderComparator.sort(mappings);
        assertThat(mappings).as("le repli du contrat est enregistre").anyMatch(ContractFallbackHandlerMapping.class::isInstance);

        Map<String, String> outcomes = new TreeMap<>();
        for (Operation operation : operations) {
            outcomes.put(line(operation), route(mappings, operation));
        }

        List<String> unrouted = outcomes.entrySet().stream()
                .filter(e -> e.getValue().equals("aucun") || e.getValue().startsWith("erreur"))
                .map(e -> e.getKey() + (e.getValue().equals("aucun") ? "" : " -> " + e.getValue()))
                .toList();
        TreeSet<String> fallback = new TreeSet<>(outcomes.entrySet().stream().filter(e -> e.getValue().equals("repli")).map(Map.Entry::getKey).toList());
        long routed = outcomes.values().stream().filter("routeur"::equals).count();

        System.out.printf("OpenApiContractCoverageTest : %d operations — %d servies par un routeur, %d par le repli 501, %d en 404/405%n",
                operations.size(), routed, fallback.size(), unrouted.size());

        assertThat(unrouted).as("operations du contrat qui repondraient 404 ou 405").isEmpty();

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
            fail(String.format("L'inventaire des operations sans routeur a change (%s).%n"
                            + "PERDENT LEUR ROUTEUR (%d) — regression, a corriger :%n  %s%n"
                            + "ONT GAGNE UN ROUTEUR (%d) — retirer leur ligne (CONTRACT_COVERAGE_UPDATE=true) :%n  %s%n",
                    INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    @Test
    @DisplayName("chaque operation du repli repond 501 feature_disabled en HTTP, jeton plateforme compris")
    void everyFallbackOperationAnswers501() throws IOException {
        Map<String, Operation> bySignature = new TreeMap<>();
        for (Operation operation : ContractOperations.load()) {
            bySignature.put(line(operation), operation);
        }
        TreeSet<String> inventory = readInventory();
        // Vide depuis l'intégration du 2026-10-14 (L01, L02) : la boucle ne vérifie alors rien, et c'est
        // everyOperationReachesAHandlerOrTheFallback qui garde qu'aucune opération ne retombe au repli.

        String admin = FullContext.platformAdminToken();
        List<String> wrong = new ArrayList<>();
        for (String line : inventory) {
            Operation operation = bySignature.get(line);
            if (operation == null) {
                wrong.add(line + " : absente de merged.yaml");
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
                wrong.add(line + " : " + result.getStatus() + " " + body);
            }
        }
        assertThat(wrong).as("operations du repli qui ne repondent pas 501 feature_disabled").isEmpty();
    }

    /**
     * Un client qui suit le contrat envoie l'{@code Accept} de la réponse déclarée, pas {@code *}{@code /*} : chaque
     * type 2xx du contrat doit atteindre le MÊME routeur. Sinon la requête conforme tombe au repli (501) alors que
     * l'opération est servie — trouvé le 2026-11-05 par la suite MCP en direct : {@code PATCH /workflows/{id}/runs/{id}}
     * déclare {@code jobrun+json}, sa route n'acceptait que {@code workflowrun+json}, et {@code cancel_workflow_run}
     * répondait 501. Aucun écart au 2026-11-05 : un nouveau fait échouer le test ({@value #ACCEPT_INVENTORY}, absent, reste vide).
     */
    @Test
    @DisplayName("chaque type de reponse 2xx du contrat, envoye en Accept, atteint le routeur de l'operation")
    void everyDeclaredResponseTypeReachesTheRouter() throws IOException {
        List<HandlerMapping> mappings = new ArrayList<>(this.context.getBeansOfType(HandlerMapping.class).values());
        AnnotationAwareOrderComparator.sort(mappings);
        TreeSet<String> missed = new TreeSet<>();
        for (Operation operation : ContractOperations.load()) {
            if (!"routeur".equals(route(mappings, operation, MediaType.ALL))) {
                continue;
            }
            for (MediaType type : operation.responseContentTypes()) {
                if (type.isWildcardType() || type.isWildcardSubtype()) {
                    continue;
                }
                String outcome = route(mappings, operation, new MediaType(type.getType(), type.getSubtype()));
                if (!"routeur".equals(outcome)) {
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
            fail(String.format("Les types de reponse du contrat refuses par leur routeur ont change (%s).%n"
                            + "NOUVEAUX (%d) — un client conforme recevrait 501, a corriger :%n  %s%n"
                            + "CORRIGES (%d) — retirer leur ligne (CONTRACT_COVERAGE_UPDATE=true) :%n  %s%n",
                    ACCEPT_INVENTORY, appeared.size(), String.join("\n  ", appeared), gone.size(), String.join("\n  ", gone)));
        }
    }

    // --- outillage -----------------------------------------------------------------------------

    /**
     * Qui sert l'operation : "routeur", "repli", "aucun" (404 / 405), ou "erreur <type>" si un
     * mapping leve en cherchant son handler — une vraie requete leverait de meme : ce n'est pas
     * une operation servie, et ce n'est pas avale.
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
                return "erreur " + error.getClass().getSimpleName() + " (" + mapping.getClass().getSimpleName() + ") : " + error.getMessage();
            }
            if (handler == null) {
                continue;
            }
            if (handler instanceof ResourceWebHandler) {
                return "aucun";
            }
            return mapping instanceof ContractFallbackHandlerMapping ? "repli" : "routeur";
        }
        return "aucun";
    }

    private static MockServerWebExchange exchange(Operation operation, MediaType accept) {
        MockServerHttpRequest.BodyBuilder request = MockServerHttpRequest.method(operation.method(), uri(operation))
                .accept(accept);
        if (operation.requestContentType() != null) {
            request.contentType(MediaType.parseMediaType(operation.requestContentType()));
        }
        return MockServerWebExchange.from(request.build());
    }

    /** {@code /api/v1} + chemin, variables remplies, discriminant de requete pose. */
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
        // Les parametres que le contrat declare obligatoires : un client genere les envoie, et
        // certains routeurs les exigent dans leur predicat (/verifications, /code?download).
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
