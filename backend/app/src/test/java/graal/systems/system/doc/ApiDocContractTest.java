package graal.systems.system.doc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.disabled.ContractOperations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le document de la documentation interactive ({@link ApiDocContract}) : le contrat tel quel, en un seul
 * fichier, avec ses seuls ajustements de présentation (D3, 2026-10-27).
 */
class ApiDocContractTest {

    private static String json;
    private static JsonNode document;

    @BeforeAll
    static void build() {
        byte[] bytes = ApiDocContract.fromClasspath("/api/v1");
        json = new String(bytes, StandardCharsets.UTF_8);
        document = JsonMapper.builder().build().readTree(bytes);
    }

    @Test
    @DisplayName("autonome : plus aucune référence à common-v100.yaml, et ses schémas sont dans le document")
    void selfContained() {
        assertThat(json).doesNotContain("common-v100.yaml#");
        assertThat(document.at("/components/schemas/Error").isObject()).isTrue();
        assertThat(json).contains("\"$ref\":\"#/components/schemas/Error\"");
    }

    @Test
    @DisplayName("toutes les opérations du contrat, ni plus ni moins (même compte que le repli du contrat)")
    void everyOperation() {
        int operations = 0;
        Set<String> methods = Set.of("get", "put", "post", "delete", "patch");
        for (Map.Entry<String, JsonNode> path : document.get("paths").properties()) {
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                if (methods.contains(op.getKey())) {
                    operations++;
                }
            }
        }
        assertThat(operations).isEqualTo(ContractOperations.load().size());
    }

    @Test
    @DisplayName("X-Tenant : retiré des opérations, porté par le schéma de sécurité tenant ; serveur = cette API")
    void tenantHeaderBecomesASecurityScheme() {
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, JsonNode> path : document.get("paths").properties()) {
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                JsonNode parameters = op.getValue().get("parameters");
                if (parameters != null) {
                    for (JsonNode parameter : parameters) {
                        if ("header".equals(parameter.path("in").asString()) && "X-Tenant".equalsIgnoreCase(parameter.path("name").asString())) {
                            offenders.add(op.getKey() + " " + path.getKey());
                        }
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
        assertThat(document.at("/servers/0/url").asString()).isEqualTo("/api/v1");
        assertThat(document.at("/components/securitySchemes/tenant/in").asString()).isEqualTo("header");
        assertThat(document.at("/components/securitySchemes/bearer/scheme").asString()).isEqualTo("bearer");
        assertThat(document.at("/components/securitySchemes/internal").isMissingNode()).isTrue();
        // Une opération publique le reste.
        assertThat(document.at("/paths/~1docs/get/security").isArray()).isTrue();
        assertThat(document.at("/paths/~1docs/get/security").size()).isZero();
    }

    @Test
    @DisplayName("le contrat ne change pas : une date reste une chaîne, on/off/yes/no aussi (YAML 1.2)")
    void scalarsAreUnchanged() {
        String yaml = """
                openapi: 3.0.3
                paths: {}
                components:
                  schemas:
                    A:
                      type: object
                      example:
                        day: 2026-10-27
                        at: 2026-10-27T10:00:00Z
                        on: off
                        flag: true
                        n: 42
                """;
        Map<String, Object> merged = ApiDocContract.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> doc = ApiDocContract.assemble(merged, Map.of(), "/api/v1");
        JsonNode example = JsonMapper.builder().build().readTree(ApiDocContract.toJson(doc)).at("/components/schemas/A/example");
        assertThat(example.get("day").isString()).isTrue();
        assertThat(example.get("day").asString()).isEqualTo("2026-10-27");
        assertThat(example.get("at").asString()).isEqualTo("2026-10-27T10:00:00Z");
        assertThat(example.get("on").asString()).isEqualTo("off");
        assertThat(example.get("flag").isBoolean()).isTrue();
        assertThat(example.get("n").asInt()).isEqualTo(42);
    }

    @Test
    @DisplayName("un schéma commun homonyme d'un schéma du contrat, au contenu différent : renommé Common<Nom>, jamais écrasé")
    @SuppressWarnings("unchecked")
    void aCollisionIsRenamed() {
        // merged : Details (local) et une référence à common#Details ; common : Details, référencé par Payment.
        Map<String, Object> merged = Map.of(
                "paths", Map.of("/a", Map.of("get", Map.of("responses", Map.of("200", Map.of("content", Map.of("application/json",
                        Map.of("schema", Map.of("$ref", "common-v100.yaml#/components/schemas/Details")))))))),
                "components", Map.of("schemas", Map.of(
                        "Details", Map.of("type", "string"),
                        "Local", Map.of("$ref", "#/components/schemas/Details"))));
        Map<String, Object> common = Map.of("components", Map.of("schemas", Map.of(
                "Details", Map.of("type", "object"),
                "Payment", Map.of("properties", Map.of("details", Map.of("$ref", "#/components/schemas/Details")),
                        "discriminator", Map.of("propertyName", "kind", "mapping", Map.of("x", "#/components/schemas/Details"))))));

        Map<String, Object> doc = ApiDocContract.assemble(merged, common, "/api/v1");
        JsonNode node = JsonMapper.builder().build().readTree(ApiDocContract.toJson(doc));
        assertThat(node.at("/components/schemas/Details/type").asString()).isEqualTo("string");
        assertThat(node.at("/components/schemas/CommonDetails/type").asString()).isEqualTo("object");
        assertThat(node.at("/components/schemas/Local/$ref").asString()).isEqualTo("#/components/schemas/Details");
        assertThat(node.at("/components/schemas/Payment/properties/details/$ref").asString()).isEqualTo("#/components/schemas/CommonDetails");
        assertThat(node.at("/components/schemas/Payment/discriminator/mapping/x").asString()).isEqualTo("#/components/schemas/CommonDetails");
        assertThat(node.at("/paths/~1a/get/responses/200/content/application~1json/schema/$ref").asString())
                .isEqualTo("#/components/schemas/CommonDetails");

        // Le même contenu des deux côtés : un seul schéma, pas de renommage.
        Map<String, Object> same = Map.of("components", Map.of("schemas", Map.of("Details", Map.of("type", "string"))));
        Map<String, Object> once = ApiDocContract.assemble(merged, same, "/api/v1");
        assertThat((Map<String, Object>) ((Map<String, Object>) once.get("components")).get("schemas")).doesNotContainKey("CommonDetails");
    }

    @Test
    @DisplayName("le vrai contrat : common#Details (moyen de paiement) entre sous CommonDetails, Details du contrat intact")
    void theRealCollision() {
        assertThat(document.at("/components/schemas/CommonDetails").isObject()).isTrue();
        assertThat(document.at("/components/schemas/Details").isObject()).isTrue();
        assertThat(json).contains("\"$ref\":\"#/components/schemas/CommonDetails\"");
    }
}
