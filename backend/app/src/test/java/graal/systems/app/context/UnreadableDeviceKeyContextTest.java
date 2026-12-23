package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code s_system.device} row whose public key is unreadable (2026-10-03, found through the
 * pollution of the write sweep) made every read of the tenant's devices fail with 500,
 * hence every job deletion: a denial of service through one row. From now on the device is read without
 * key (WARN), stays listed and deletable, and signs nothing anymore.
 */
class UnreadableDeviceKeyContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final MediaType DEVICE = MediaType.parseMediaType("application/vnd.graal.systems.v1.device+json");

    private final String device = "unreadable-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.device(id, tenant_id, name, type, created, updated, public_key, trusted) values "
                + "('" + this.device + "', '" + TENANT_A + "', '" + this.device + "', 'kubernetes', now(), now(), 'not-a-key', false)");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.device where id = '" + this.device + "'");
    }

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private String job() {
        String id = "unreadable-job-" + UUID.randomUUID();
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + id + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', 'c7-project-a', now(), 'unreadable key', 0, '{}', '{}', "
                + "'" + id + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)");
        return id;
    }

    @Test
    @DisplayName("an unreadable device key no longer makes the deletion of a tenant's job fail")
    void aJobIsStillDeleted() {
        String job = job();
        EntityExchangeResult<String> deleted = this.client.delete().uri("/api/v1/jobs/" + job)
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + alice())
                .exchange().expectBody(String.class).returnResult();
        assertThat(deleted.getStatus().value()).as(deleted.getResponseBody()).isEqualTo(202);
    }

    @Test
    @DisplayName("the unreadable device stays listed (so it can be deleted), without a key")
    void theDeviceIsStillListed() {
        EntityExchangeResult<String> listed = this.client.get().uri("/api/v1/devices")
                .header("X-Tenant", TENANT_A).header("Authorization", "Bearer " + alice()).accept(DEVICE)
                .exchange().expectBody(String.class).returnResult();
        assertThat(listed.getStatus().value()).as(listed.getResponseBody()).isEqualTo(200);
        assertThat(listed.getResponseBody()).contains(this.device);
    }
}
