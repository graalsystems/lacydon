package graal.systems.app.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security review of 2026-11-25: {@code POST /api/v1/actions} ({@code clean-tenant}, {@code prepare-tenant},
 * {@code reindex}…) acts on the tenant NAMED in the body and only required an authenticated token — a member of A
 * ran {@code clean-tenant} on B. From now on {@code isPlatformAdministrator()} only, like {@code /tenants}.
 */
class ActionsArePlatformOnlyContextTest extends FullContextTest {

    static final MediaType ACTION = MediaType.parseMediaType("application/vnd.graal.systems.v1.action+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private int status(String token, String tenantHeader, String body) {
        return this.client.post().uri("/api/v1/actions").accept(ACTION).contentType(ACTION)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenantHeader)
                .bodyValue(body).exchange().expectBody(String.class).returnResult().getStatus().value();
    }

    @Test
    @DisplayName("a member without an assignment and a Tenant Administrator of A: 403 on each action, on B as on A")
    void onlyThePlatformRunsActions() {
        List<String> violations = new ArrayList<>();
        for (String subject : new String[]{"sub-c", "sub-a"}) {
            String token = FullContext.userToken(FullContext.REALM_A, subject);
            for (String type : new String[]{"clean-tenant", "prepare-tenant", "force-update-status", "reindex", "prepare-projects"}) {
                for (String target : new String[]{FullContext.TENANT_B, FullContext.TENANT_A}) {
                    int status = status(token, FullContext.TENANT_A, "{\"type\":\"" + type + "\",\"metadata\":{\"tenant\":\"" + target + "\"}}");
                    if (status != 403) {
                        violations.add(subject + " " + type + " sur " + target + " → " + status);
                    }
                }
            }
        }
        assertThat(violations).as("actions that do not return 403 outside the platform administrator").isEmpty();
    }

    @Test
    @DisplayName("the platform administrator passes the guard (an unknown action: 400, not 403)")
    void thePlatformAdministratorPassesTheGuard() {
        assertThat(status(FullContext.platformAdminToken(), FullContext.ADMIN_TENANT,
                "{\"type\":\"action-unknown\",\"metadata\":{\"tenant\":\"" + FullContext.TENANT_A + "\"}}")).isEqualTo(400);
    }
}
