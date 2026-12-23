package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionTestRuns;
import graal.systems.system.domain.DataConnectionManager;
import graal.systems.system.port.ConnectionTestRunInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0071, addendum of 2026-11-04, in the REAL context: the manager of the connection test by a run is
 * wired (disabled by default: direct call, as on k3d and on premises), and the test's {@code system} job
 * cannot be started by {@code POST /jobs/{id}/runs} — only the manager sets the Reactor context marker.
 */
class ConnectionTestRunContextTest extends FullContextTest {

    static final MediaType RUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("wiring: the port exists, disabled by default, and DataConnectionManager receives it")
    void wired() {
        ConnectionTestRunInputPort port = this.context.getBean(ConnectionTestRunInputPort.class);
        assertThat(port.enabled()).isFalse();
        assertThat(this.context.getBean(DataConnectionManager.class)).extracting("connectionTestRuns").isSameAs(port);
    }

    @Test
    @DisplayName("POST /jobs/{id}/runs on the test's system job: 400 JOB_INVALID, no run written")
    void theTestJobCannotBeLaunchedByHand() {
        String id = "c7-conn-test-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', null, 'system', '" + FullContext.ADMIN_TENANT + "', '" + FullContext.ADMIN_PROJECT + "', now(), 'test', 0, "
                + "'{\"" + ConnectionTestRuns.JOB_MARKER + "\":true}', '{}', '" + ConnectionTestRuns.JOB_NAME + "', '{}', '[]', '[]', "
                + "'{\"type\":\"python\",\"file\":\"exfiltre.py\"}', '[]', null, 120, now(), 'c7-admin', false)");

        EntityExchangeResult<String> result = this.client.post().uri("/api/v1/jobs/" + id + "/runs")
                .header("Authorization", "Bearer " + FullContext.platformAdminToken()).header("X-Tenant", FullContext.ADMIN_TENANT)
                .contentType(RUN).accept(MediaType.ALL)
                .bodyValue(Map.of("infrastructure_id", FullContext.ADMIN_INFRASTRUCTURE))
                .exchange().expectBody(String.class).returnResult();

        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(400);
        assertThat(result.getResponseBody()).contains("JOB_INVALID").contains("connections/{connectionId}/test");
        assertThat(FullContext.queryString("select count(*)::text from s_system.run where job_id = '" + id + "'")).isEqualTo("0");
    }
}
