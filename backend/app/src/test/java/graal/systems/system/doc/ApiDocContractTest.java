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
 * The interactive documentation's document ({@link ApiDocContract}): the contract as it is, in a single
 * file, with only its presentation adjustments (D3, 2026-10-27).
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
    @DisplayName("self-contained: no more reference to common-v100.yaml, and its schemas are in the document")
    void selfContained() {
        assertThat(json).doesNotContain("common-v100.yaml#");
        assertThat(document.at("/components/schemas/Error").isObject()).isTrue();
        assertThat(json).contains("\"$ref\":\"#/components/schemas/Error\"");
    }

    @Test
    @DisplayName("all the contract operations, no more no less (same count as the contract fallback)")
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
    @DisplayName("X-Tenant: removed from the operations, carried by the tenant security scheme; server = this API")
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
        // A public operation stays public.
        assertThat(document.at("/paths/~1docs/get/security").isArray()).isTrue();
        assertThat(document.at("/paths/~1docs/get/security").size()).isZero();
    }

    @Test
    @DisplayName("the contract does not change: a date stays a string, on/off/yes/no too (YAML 1.2)")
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
    @DisplayName("a common schema with the same name as a contract schema, with different content: renamed Common<Name>, never overwritten")
    @SuppressWarnings("unchecked")
    void aCollisionIsRenamed() {
        // merged: Details (local) and a reference to common#Details; common: Details, referenced by Payment.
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

        // The same content on both sides: a single schema, no renaming.
        Map<String, Object> same = Map.of("components", Map.of("schemas", Map.of("Details", Map.of("type", "string"))));
        Map<String, Object> once = ApiDocContract.assemble(merged, same, "/api/v1");
        assertThat((Map<String, Object>) ((Map<String, Object>) once.get("components")).get("schemas")).doesNotContainKey("CommonDetails");
    }

    @Test
    @DisplayName("the real contract: common#Details (payment method) goes in as CommonDetails, the contract's Details intact")
    void theRealCollision() {
        assertThat(document.at("/components/schemas/CommonDetails").isObject()).isTrue();
        assertThat(document.at("/components/schemas/Details").isObject()).isTrue();
        assertThat(json).contains("\"$ref\":\"#/components/schemas/CommonDetails\"");
    }
}
