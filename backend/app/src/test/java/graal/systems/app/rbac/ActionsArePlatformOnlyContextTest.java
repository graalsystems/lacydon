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
 * Revue sécurité du 2026-11-25 : {@code POST /api/v1/actions} ({@code clean-tenant}, {@code prepare-tenant},
 * {@code reindex}…) agit sur le locataire NOMMÉ dans le corps et n'exigeait qu'un jeton authentifié — un membre de A
 * lançait {@code clean-tenant} sur B. Désormais {@code isPlatformAdministrator()} seul, comme {@code /tenants}.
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
    @DisplayName("un membre sans affectation et un Tenant Administrator de A : 403 sur chaque action, sur B comme sur A")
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
        assertThat(violations).as("actions qui ne rendent pas 403 hors administrateur de la plateforme").isEmpty();
    }

    @Test
    @DisplayName("l'administrateur de la plateforme passe la garde (une action inconnue : 400, pas 403)")
    void thePlatformAdministratorPassesTheGuard() {
        assertThat(status(FullContext.platformAdminToken(), FullContext.ADMIN_TENANT,
                "{\"type\":\"action-inconnue\",\"metadata\":{\"tenant\":\"" + FullContext.TENANT_A + "\"}}")).isEqualTo(400);
    }
}
