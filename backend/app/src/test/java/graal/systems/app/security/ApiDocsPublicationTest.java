package graal.systems.app.security;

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
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the security chain opens for the API documentation (D3, 2026-10-27): the page and its
 * files always; the contract ONLY if the operator publishes it ({@code graal.system.api-docs.public}).
 * The closed-by-default case is also measured in the real context ({@code ApiDocsContextTest}).
 */
class ApiDocsPublicationTest {

    private static boolean matches(ServerWebExchangeMatcher matcher, MockServerHttpRequest request) {
        return Boolean.TRUE.equals(matcher.matches(MockServerWebExchange.from(request))
                .map(ServerWebExchangeMatcher.MatchResult::isMatch).block());
    }

    @Test
    @DisplayName("the page and its files are public (GET only); the contract is not by default")
    void pageAndAssetsArePublicTheContractIsNot() {
        assertThat(matches(GraalSecurityConfig.PUBLIC_MATCHER, MockServerHttpRequest.get("/api/v1/docs").build())).isTrue();
        assertThat(matches(GraalSecurityConfig.PUBLIC_MATCHER, MockServerHttpRequest.get("/api/v1/docs/assets/swagger-ui-bundle.js").build())).isTrue();
        assertThat(matches(GraalSecurityConfig.PUBLIC_MATCHER, MockServerHttpRequest.post("/api/v1/docs").build())).isFalse();
        assertThat(matches(GraalSecurityConfig.PUBLIC_MATCHER, MockServerHttpRequest.get("/api/v1/docs/openapi.json").build())).isFalse();
        assertThat(matches(GraalSecurityConfig.PUBLIC_MATCHER, MockServerHttpRequest.get("/api/v1/docs/assets/a/b").build())).isFalse();
        assertThat(matches(GraalSecurityConfig.apiDocsContractMatcher(false), MockServerHttpRequest.get("/api/v1/docs/openapi.json").build())).isFalse();
    }

    @Test
    @DisplayName("published: the contract alone opens, read-only, and nothing else of the API")
    void publishedOpensOnlyTheContract() {
        ServerWebExchangeMatcher published = GraalSecurityConfig.apiDocsContractMatcher(true);
        assertThat(matches(published, MockServerHttpRequest.get("/api/v1/docs/openapi.json").build())).isTrue();
        assertThat(matches(published, MockServerHttpRequest.post("/api/v1/docs/openapi.json").build())).isFalse();
        assertThat(matches(published, MockServerHttpRequest.get("/api/v1/projects").build())).isFalse();
        assertThat(matches(published, MockServerHttpRequest.get("/api/v1/docs/openapi.json.bak").build())).isFalse();
    }
}
