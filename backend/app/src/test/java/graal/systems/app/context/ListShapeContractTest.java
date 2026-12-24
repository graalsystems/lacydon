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
 * The served SHAPE of each list of the contract is the one {@code merged.yaml} declares: a bare
 * array ({@code type: array}) or a page ({@code $ref …Page}, object with {@code content}).
 *
 * <p>Why (2026-10-30): {@code GET /streams} had always returned a page while the contract
 * declared an array; the console, which followed the contract, fell into its error boundary in
 * prod. No test compared the REAL response with the declaration: {@code ContractStabilityTest} reads
 * the contract alone, {@code OpenApiContractCoverageTest} only looks at routing.</p>
 *
 * <p>How: in the real context, each {@code GET} of the contract WITHOUT a path variable or
 * mandatory parameter, whose 200 response is an array or a page, is called by the platform
 * administrator on the tenant {@code graal-admin}. Only a 200 response is judged (an empty list
 * keeps its shape: {@code []} or {@code {"content":[],…}}); the others are printed, not
 * judged. Lists under a resource ({@code /projects/{projectId}/jobs}) are not covered
 * here; the static reading of 2026-10-30 (ports {@code Mono<Page<…>>} matched with their handlers)
 * found no other deviation there.</p>
 */
class ListShapeContractTest extends FullContextTest {

    /** The number of top-level lists judged on a 200: 54 measured on 2026-10-30; it does not go down silently. */
    private static final int AT_LEAST_JUDGED = 50;

    @Test
    @DisplayName("each list of the contract returns the declared shape (array or page), GET /streams included")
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
                    : body.startsWith("{") && body.contains("\"content\"") ? "page" : "other";
            if (!served.equals(list.shape())) {
                wrong.put(list.operationId() + " GET " + path, "declares " + list.shape() + ", serves " + served);
            }
            // 2026-10-31: without size, the page served at the size the contract declares by default (#484: 200 declared,
            //     20 served).
            if ("page".equals(served) && list.sizeDefault() != null) {
                tools.jackson.databind.JsonNode size = tools.jackson.databind.json.JsonMapper.builder().build().readTree(body).path("size");
                if (size.isNumber()) {
                    sized.add(path);
                    if (!list.sizeDefault().equals(size.asText())) {
                        wrong.put(list.operationId() + " GET " + path, "declares size=" + list.sizeDefault() + " by default, serves size=" + size.asText());
                    }
                }
            }
        });

        System.out.printf("ListShapeContractTest: %d lists judged, %d not judged %s%n", judged.size(), unjudged.size(), unjudged);
        assertThat(wrong).as("lists whose served shape is not the one in the contract").isEmpty();
        assertThat(judged).as("lists judged on a 200").contains("/streams").hasSizeGreaterThanOrEqualTo(AT_LEAST_JUDGED);
        System.out.printf("ListShapeContractTest: %d pages judged on their default size %s%n", sized.size(), sized);
        assertThat(sized).as("pages whose size served without a parameter is compared with the declared default")
                .contains("/streams", "/jobs", "/graphs", "/datawarehouses");
    }

    /** {@code sizeDefault}: the declared default of the query parameter {@code size}, {@code null} if there is none. */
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

    /** {@code path -> (operationId, media 200, array|page)} for the top-level GETs. */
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
