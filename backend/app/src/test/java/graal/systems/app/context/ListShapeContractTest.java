package graal.systems.app.context;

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
import org.springframework.http.MediaType;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La FORME servie de chaque liste du contrat est celle que {@code merged.yaml} declare : un tableau
 * nu ({@code type: array}) ou une page ({@code $ref …Page}, objet a {@code content}).
 *
 * <p>Pourquoi (2026-10-30) : {@code GET /streams} rendait une page depuis toujours alors que le contrat
 * declarait un tableau ; la console, qui suivait le contrat, tombait dans sa frontiere d'erreur en
 * prod. Aucun test ne comparait la reponse REELLE a la declaration : {@code ContractStabilityTest} lit
 * le contrat seul, {@code OpenApiContractCoverageTest} ne regarde que le routage.</p>
 *
 * <p>Comment : dans le vrai contexte, chaque {@code GET} du contrat SANS variable de chemin ni
 * parametre obligatoire, dont la reponse 200 est un tableau ou une page, est appele par l'administrateur
 * de la plateforme sur le locataire {@code graal-admin}. Seule une reponse 200 est jugee (une liste
 * vide garde sa forme : {@code []} ou {@code {"content":[],…}}) ; les autres sont imprimees, pas
 * jugees. Les listes sous une ressource ({@code /projects/{projectId}/jobs}) ne sont pas couvertes
 * ici ; le releve statique du 2026-10-30 (ports {@code Mono<Page<…>>} rapproches de leurs handlers)
 * n'y a trouve aucun autre ecart.</p>
 */
class ListShapeContractTest extends FullContextTest {

    /** Le nombre de listes de premier niveau jugees sur une 200 : 54 mesurees le 2026-10-30 ; il ne baisse pas en silence. */
    private static final int AT_LEAST_JUDGED = 50;

    @Test
    @DisplayName("chaque liste du contrat rend la forme declaree (tableau ou page), GET /streams compris")
    void everyListAnswersTheDeclaredShape() {
        String admin = FullContext.platformAdminToken();
        Map<String, String> wrong = new TreeMap<>();
        Map<String, String> unjudged = new TreeMap<>();
        List<String> judged = new ArrayList<>();
        List<String> sized = new ArrayList<>();

        lists().forEach((path, list) -> {
            var result = this.client.get().uri("/api/v1" + path)
                    .header("Authorization", "Bearer " + admin)
                    .header("X-Tenant", "graal-admin")
                    .accept(MediaType.parseMediaType(list.media()))
                    .exchange().expectBody(String.class).returnResult();
            String body = result.getResponseBody() == null ? "" : result.getResponseBody().strip();
            if (result.getStatus().value() != 200) {
                unjudged.put(path, String.valueOf(result.getStatus().value()));
                return;
            }
            judged.add(path);
            String served = body.startsWith("[") ? "array"
                    : body.startsWith("{") && body.contains("\"content\"") ? "page" : "autre";
            if (!served.equals(list.shape())) {
                wrong.put(list.operationId() + " GET " + path, "declare " + list.shape() + ", sert " + served);
            }
            // 2026-10-31 : sans size, la page servie a la taille que le contrat declare par defaut (#484 : 200 declare, 20 servi).
            if ("page".equals(served) && list.sizeDefault() != null) {
                tools.jackson.databind.JsonNode size = tools.jackson.databind.json.JsonMapper.builder().build().readTree(body).path("size");
                if (size.isNumber()) {
                    sized.add(path);
                    if (!list.sizeDefault().equals(size.asText())) {
                        wrong.put(list.operationId() + " GET " + path, "declare size=" + list.sizeDefault() + " par defaut, sert size=" + size.asText());
                    }
                }
            }
        });

        System.out.printf("ListShapeContractTest : %d listes jugees, %d non jugees %s%n", judged.size(), unjudged.size(), unjudged);
        assertThat(wrong).as("listes dont la forme servie n'est pas celle du contrat").isEmpty();
        assertThat(judged).as("listes jugees sur une 200").contains("/streams").hasSizeGreaterThanOrEqualTo(AT_LEAST_JUDGED);
        System.out.printf("ListShapeContractTest : %d pages jugees sur leur size par defaut %s%n", sized.size(), sized);
        assertThat(sized).as("pages dont la size servie sans parametre est comparee au defaut declare")
                .contains("/streams", "/jobs", "/graphs", "/datawarehouses");
    }

    /** {@code sizeDefault} : le défaut déclaré du paramètre de requête {@code size}, {@code null} s'il n'y en a pas. */
    record ListOperation(String operationId, String media, String shape, String sizeDefault) {
    }

    private static String sizeDefault(Object parameters) {
        if (!(parameters instanceof List<?> list)) {
            return null;
        }
        return list.stream()
                .filter(p -> p instanceof Map<?, ?> m && "size".equals(m.get("name")) && "query".equals(m.get("in")))
                .map(p -> ((Map<?, ?>) p).get("schema"))
                .filter(s -> s instanceof Map<?, ?> m && m.get("default") != null)
                .map(s -> String.valueOf(((Map<?, ?>) s).get("default")))
                .findFirst().orElse(null);
    }

    /** {@code chemin -> (operationId, media 200, array|page)} pour les GET de premier niveau. */
    @SuppressWarnings("unchecked")
    static Map<String, ListOperation> lists() {
        Map<String, ListOperation> lists = new TreeMap<>();
        Map<String, Object> contract;
        try (InputStream in = ListShapeContractTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(16 * 1024 * 1024);
            contract = new Yaml(new SafeConstructor(options)).load(in);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        ((Map<String, Object>) contract.get("paths")).forEach((path, item) -> {
            if (path.contains("{") || path.contains("?") || !(((Map<String, Object>) item).get("get") instanceof Map<?, ?> get)) {
                return;
            }
            Object parameters = get.get("parameters");
            if (parameters instanceof List<?> list && list.stream().anyMatch(p -> p instanceof Map<?, ?> m
                    && "query".equals(m.get("in")) && Boolean.TRUE.equals(m.get("required")))) {
                return;
            }
            Map<?, ?> responses = (Map<?, ?>) get.get("responses");
            Object ok = responses.containsKey("200") ? responses.get("200") : responses.get(200);
            if (!(ok instanceof Map<?, ?> okMap) || !(okMap.get("content") instanceof Map<?, ?> content)) {
                return;
            }
            for (Map.Entry<?, ?> media : content.entrySet()) {
                if (!(media.getValue() instanceof Map<?, ?> m) || !(m.get("schema") instanceof Map<?, ?> schema)) {
                    continue;
                }
                String shape = "array".equals(schema.get("type")) ? "array"
                        : String.valueOf(schema.get("$ref")).endsWith("Page") ? "page" : null;
                if (shape != null && String.valueOf(media.getKey()).contains("json")) {
                    lists.put(path, new ListOperation(String.valueOf(get.get("operationId")), String.valueOf(media.getKey()), shape, sizeDefault(parameters)));
                    return;
                }
            }
        });
        return lists;
    }
}
