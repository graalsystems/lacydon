package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import static org.assertj.core.api.Assertions.assertThat;

/** An authenticated request that does not name its organization says which header is missing. */
class MissingTenantContextTest extends FullContextTest {

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> get(String path, String tenant) {
        var request = this.client.get().uri(path)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"));
        if (tenant != null) {
            request.header("X-Tenant", tenant);
        }
        return request.exchange().expectBody(String.class).returnResult();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/projects", "/api/v1/users", "/api/v1/tickets", "/api/v1/notifications"})
    @DisplayName("without X-Tenant, or with an empty one: 400 MISSING_PARAMETER that names it")
    void missingHeader(String path) {
        for (String tenant : new String[]{null, ""}) {
            EntityExchangeResult<String> answer = get(path, tenant);

            assertThat(answer.getStatus().value()).as("'%s': %s", tenant, answer.getResponseBody()).isEqualTo(400);
            assertThat(answer.getResponseBody()).as("'%s'", tenant).contains("MISSING_PARAMETER", "X-Tenant");
        }
    }

    @Test
    @DisplayName("an unknown organization is still a plain 401, which does not tell whether it exists")
    void unknownTenant() {
        EntityExchangeResult<String> answer = get("/api/v1/projects", "no-such-organization");

        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(401);
    }
}
