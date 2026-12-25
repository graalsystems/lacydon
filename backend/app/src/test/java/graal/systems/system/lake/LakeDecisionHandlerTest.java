package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static graal.systems.system.lake.LakeEngineFixture.golden;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The endpoint as the engine calls it, and as someone else would try to. */
class LakeDecisionHandlerTest {

    /** Dummy keys, composed so that nothing in git looks like a secret. */
    private static final String KEY = String.join("-", "key", "of", "dwh-1", "current");
    private static final String PREVIOUS = String.join("-", "key", "of", "dwh-1", "previous");
    private static final String OTHER = String.join("-", "key", "of", "dwh-2");

    private final LakeEngineFixture lake = new LakeEngineFixture();
    /** The keys of dwh-1 of tenant 1, and of dwh-2 of tenant 2. */
    private final List<String> accepted = new ArrayList<>(List.of(KEY, PREVIOUS));
    private final WebTestClient web = client(this.lake.port(true));

    @SuppressWarnings("unchecked")
    private WebTestClient client(LakeAccessInputPort port) {
        EngineDecisionKeysAdapter keys = (tenant, warehouse) -> Mono.just(
                "1".equals(tenant.getId()) && "dwh-1".equals(warehouse) ? this.accepted
                        : "2".equals(tenant.getId()) && "dwh-2".equals(warehouse) ? List.of(OTHER) : List.of());
        ObjectProvider<EngineDecisionKeysAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(keys);
        TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
        when(tenants.findTenantById(anyString())).thenAnswer(i -> Mono.just(LakeEngineFixture.tenant(i.getArgument(0))));
        RouterFunction<ServerResponse> routes = new LakeDecisionConfig().lakeDecisionRouterFunction(port, tenants, provider, false);
        return WebTestClient.bindToRouterFunction(routes).build();
    }

    private static ObjectNode withKey(ObjectNode body, String key) {
        ((ObjectNode) body.at("/input/context/properties")).put(EngineQuestion.KEY_PROPERTY, key);
        return body;
    }

    private WebTestClient.ResponseSpec post(String path, Object body) {
        return this.web.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(body.toString()).exchange();
    }

    private String answer(String kind, ObjectNode body) {
        return post("/api/v1/lake-decisions/1/dwh-1/" + kind, withKey(body, KEY)).expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
    }

    @Test
    @DisplayName("the four questions are answered in the shape the engine reads")
    void answers() {
        assertThat(answer("allow", golden("allow-SelectFromColumns", "lake~user~u2"))).isEqualTo("{\"result\":true}");
        assertThat(answer("allow", golden("allow-SelectFromColumns", "lake~user~u9"))).isEqualTo("{\"result\":false}");
        assertThat(answer("batch", golden("batch-FilterTables", "lake~user~u2"))).isEqualTo("{\"result\":[0]}");
        assertThat(answer("rows", golden("rows-GetRowFilters", "lake~user~u1")))
                .isEqualTo("{\"result\":[{\"expression\":\"country = 'FR'\"}]}");
        assertThat(answer("masks", golden("masks-GetColumnMask", "lake~user~u2")))
                .contains("{\"index\":1,\"viewExpression\":{\"expression\":\"'***'\"}}");
    }

    @Test
    @DisplayName("every success carries an explicit result: an empty object would give back every row")
    void emptyIsExplicit() {
        assertThat(answer("rows", golden("rows-GetRowFilters", "lake~user~u2"))).isEqualTo("{\"result\":[]}");
        assertThat(answer("masks", golden("masks-GetColumnMask", "lake~user~clear"))).isEqualTo("{\"result\":[]}");
        assertThat(answer("batch", golden("batch-FilterTables", "lake~user~u9"))).isEqualTo("{\"result\":[]}");
    }

    @Test
    @DisplayName("a wrong key, no key, the key of another warehouse or of another tenant: refused")
    void keys() {
        ObjectNode body = golden("rows-GetRowFilters", "lake~user~u2");
        post("/api/v1/lake-decisions/1/dwh-1/rows", withKey(body, "nope")).expectStatus().isForbidden().expectBody().isEmpty();
        post("/api/v1/lake-decisions/1/dwh-1/rows", withKey(body, "")).expectStatus().isForbidden();
        post("/api/v1/lake-decisions/1/dwh-1/rows", withKey(body, OTHER)).expectStatus().isForbidden();
        post("/api/v1/lake-decisions/2/dwh-2/rows", withKey(body, KEY)).expectStatus().isForbidden();
        post("/api/v1/lake-decisions/2/dwh-1/rows", withKey(body, KEY)).expectStatus().isForbidden();
        post("/api/v1/lake-decisions/1/dwh-9/rows", withKey(body, KEY)).expectStatus().isForbidden();
        post("/api/v1/lake-decisions/1/dwh-1/allow", withKey(golden("allow-ExecuteQuery", "lake~user~u2"), "nope")).expectStatus().isForbidden();
        ((ObjectNode) body.at("/input/context")).remove("properties");
        post("/api/v1/lake-decisions/1/dwh-1/rows", body).expectStatus().isForbidden();
        ((ObjectNode) body.at("/input/context")).putObject("properties").putArray(EngineQuestion.KEY_PROPERTY).add(KEY);
        post("/api/v1/lake-decisions/1/dwh-1/rows", body).expectStatus().isForbidden();
        // Before the key, nothing is said of the rest: not that the question is malformed, nor that there is no such question.
        for (String unsigned : List.of("{}", "[]", "7", "", "{\"input\":7}")) {
            post("/api/v1/lake-decisions/1/dwh-1/rows", unsigned).expectStatus().isForbidden().expectBody().isEmpty();
            post("/api/v1/lake-decisions/1/dwh-1/other", unsigned).expectStatus().isForbidden();
        }
    }

    @Test
    @DisplayName("the key of the previous generation is accepted: an engine being replaced still answers")
    void previousGeneration() {
        post("/api/v1/lake-decisions/1/dwh-1/rows", withKey(golden("rows-GetRowFilters", "lake~user~u2"), PREVIOUS)).expectStatus().isOk();
    }

    @Test
    @DisplayName("through an ingress: the endpoint does not exist, even with the right key")
    void throughAnIngress() {
        for (String header : List.of("X-Real-IP", "X-Forwarded-For", "Forwarded", "x-forwarded-for")) {
            this.web.post().uri("/api/v1/lake-decisions/1/dwh-1/allow").header(header, "203.0.113.7").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(withKey(golden("allow-ExecuteQuery", "lake~user~u2"), KEY).toString()).exchange()
                    .expectStatus().isNotFound();
        }
    }

    @Test
    @DisplayName("a failing module: 503 for rows, masks and a read, nothing shown in a list")
    void failingModule() {
        this.lake.policyFails = new IllegalStateException("broken");
        post("/api/v1/lake-decisions/1/dwh-1/rows", withKey(golden("rows-GetRowFilters", "lake~user~u2"), KEY))
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE).expectHeader().valueEquals("Retry-After", 1).expectBody().isEmpty();
        post("/api/v1/lake-decisions/1/dwh-1/masks", withKey(golden("masks-GetColumnMask", "lake~user~u2"), KEY))
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE).expectBody().isEmpty();
        this.lake.catalogFails = new IllegalStateException("away");
        post("/api/v1/lake-decisions/1/dwh-1/allow", withKey(golden("allow-SelectFromColumns", "lake~user~u2"), KEY))
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answer("batch", golden("batch-FilterTables", "lake~user~u2"))).isEqualTo("{\"result\":[]}");
    }

    @Test
    @DisplayName("not a question: 400; too large: 413; another kind: 404; never a success")
    void garbage() {
        post("/api/v1/lake-decisions/1/dwh-1/rows", "not json").expectStatus().isBadRequest();
        post("/api/v1/lake-decisions/1/dwh-1/rows", "{\"input\":{\"context\":{\"properties\":{\"graal.key\":\"" + KEY + "\"}}}}").expectStatus().isBadRequest();
        post("/api/v1/lake-decisions/1/dwh-1/rows", "x".repeat(LakeDecisionHandler.MAX_BODY + 1)).expectStatus().isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        post("/api/v1/lake-decisions/1/dwh-1/other", withKey(golden("rows-GetRowFilters", "lake~user~u2"), KEY)).expectStatus().isNotFound();
        this.web.get().uri("/api/v1/lake-decisions/1/dwh-1/rows").exchange().expectStatus().isNotFound();
    }
}
