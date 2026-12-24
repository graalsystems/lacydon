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
 * A {@code s_system.enrollment} row with an unreadable certificate (2026-10-03) made the whole
 * list of the tenant's enrollments fail with 500. From now on it is read without certificate (WARN), stays
 * listed and deletable; a device claiming it would be refused (DeviceManager.enrollmentViolation).
 */
class UnreadableEnrollmentContextTest extends FullContextTest {

    static final MediaType ENROLLMENT = MediaType.parseMediaType("application/vnd.graal.systems.v1.enrollment+json");

    private final String enrollment = "unreadable-" + UUID.randomUUID();

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql("insert into s_system.enrollment(id, tenant_id, created, updated, device_certificate, platform_public_key) values "
                + "('" + this.enrollment + "', '" + FullContext.TENANT_A + "', now(), now(), 'not-a-certificate', 'not-a-key')");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.enrollment where id = '" + this.enrollment + "'");
    }

    @Test
    @DisplayName("an unreadable enrollment stays listed, and no longer brings down the list")
    void theListSurvives() {
        EntityExchangeResult<String> listed = this.client.get().uri("/api/v1/enrollments").accept(ENROLLMENT)
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .exchange().expectBody(String.class).returnResult();
        assertThat(listed.getStatus().value()).as(listed.getResponseBody()).isEqualTo(200);
        assertThat(listed.getResponseBody()).contains(this.enrollment);
    }
}
