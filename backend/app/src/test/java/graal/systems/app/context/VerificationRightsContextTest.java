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
import org.springframework.http.HttpMethod;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code /verifications} sends a code to any address: the platform administrator only, like {@code POST /messages}; a
 * wrong code costs an attempt, and at zero the code is dead.
 */
class VerificationRightsContextTest extends FullContextTest {

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private static String member() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String platform() {
        return FullContext.token("admin", "service-account-graal-internal", "graal-internal",
                Map.of("realm_access", Map.of("roles", List.of("platform-admin"))));
    }

    private EntityExchangeResult<String> call(String token, HttpMethod method, String query) {
        return this.client.method(method).uri("/api/v1/verifications?" + query)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + token)
                .exchange().expectBody(String.class).returnResult();
    }

    private static String code(String value, String code) {
        return "type=mail&value=" + value + "&code=" + code;
    }

    private static String stored(String value) {
        String id = "v-" + UUID.randomUUID();
        FullContext.sql("insert into s_notification.verification(id, verified, type, value, code, remaining_attempts, created) "
                + "values ('" + id + "', false, 'mail', '" + value + "', '111111', 4, now())");
        return id;
    }

    private static String attempts(String id) {
        return FullContext.queryString("select remaining_attempts::text from s_notification.verification where id = '" + id + "'");
    }

    @Test
    @DisplayName("a member neither sends a code nor tries one")
    void memberIsRefused() {
        String value = "m-" + UUID.randomUUID() + "@graal.test";
        String id = stored(value);
        assertThat(call(member(), HttpMethod.POST, "type=mail&value=" + value).getStatus().value()).isEqualTo(403);
        assertThat(call(member(), HttpMethod.POST, "type=nope&value=" + value).getStatus().value()).isEqualTo(403);
        assertThat(call(member(), HttpMethod.GET, code(value, "111111")).getStatus().value()).isEqualTo(403);
        assertThat(attempts(id)).isEqualTo("4");
    }

    @Test
    @DisplayName("every wrong code costs one attempt; at zero the right one is refused too")
    void attemptsRunOut() {
        String value = "a-" + UUID.randomUUID() + "@graal.test";
        String id = stored(value);
        for (int left = 3; left > 0; left--) {
            assertThat(call(platform(), HttpMethod.GET, code(value, "000000")).getResponseBody()).contains("WRONG");
            assertThat(attempts(id)).isEqualTo(String.valueOf(left));
        }
        assertThat(call(platform(), HttpMethod.GET, code(value, "000000")).getResponseBody()).contains("UPPER_LIMIT");
        assertThat(attempts(id)).isEqualTo("0");
        assertThat(call(platform(), HttpMethod.GET, code(value, "111111")).getResponseBody()).contains("UPPER_LIMIT");
    }

    @Test
    @DisplayName("the right code succeeds; an unknown type is a 400 with a code")
    void rightCodeAndUnknownType() {
        String value = "r-" + UUID.randomUUID() + "@graal.test";
        stored(value);
        assertThat(call(platform(), HttpMethod.GET, code(value, "111111")).getResponseBody()).contains("SUCCESS");
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.POST)) {
            EntityExchangeResult<String> unknown = call(platform(), method, "type=nope&value=" + value + "&code=1");
            assertThat(unknown.getStatus().value()).isEqualTo(400);
            assertThat(unknown.getResponseBody()).contains("WRONG_TYPE_PARAMETER");
        }
    }
}
