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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * No EXISTENCE ORACLE through validation (2026-10-05). A user of the tenant WITHOUT any assignment (carole)
 * replays every write of the contract with an EMPTY body and an INVALID body (well-formed JSON, wrong types).
 * Measured: 34 operations return 400 to her before any permission check. That 400 only reveals the SHAPE of the
 * contract, which is public ({@code merged.yaml}) — unless it tells a resource that exists from one that does
 * not. So the guarded rule is this: on a route that designates a resource, carole's status is the same for an
 * existing id and for a nonexistent one, unless she can READ the resource anyway
 * ({@code GET} 2xx: the 400 teaches her nothing more). Measured on 2026-10-05: no oracle (the five routes where
 * the status differs — PATCH of firewall rule, ticket, payment method, invoice, POST of runtime version —
 * designate resources she already reads). The intended gaps are in {@code rbac/permission-before-validation.tsv},
 * a list that can only shrink.
 */
class RightBeforeValidationTest extends FullContextTest {

    static final String INVENTORY = "rbac/permission-before-validation.tsv";
    static final String INVALID = "{\"name\":[\"x\"],\"description\":{\"a\":1},\"type\":[1],\"options\":\"not an object\",\"labels\":7}";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purge();
    }

    @Test
    @DisplayName("validation never distinguishes, for whoever lacks the permission, an existing resource from a nonexistent one")
    void noValidationErrorBeforeTheRight() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (WritesRequireAPermissionTest.Operation op : WritesRequireAPermissionTest.writes()) {
            if (!op.hasBody() || op.contentType().startsWith("multipart/")) {
                continue;
            }
            for (String variant : new String[]{"empty", "invalid"}) {
                String body = "PATCH".equals(op.method())
                        ? ("empty".equals(variant) ? "[]" : "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":[1]}]")
                        : ("empty".equals(variant) ? "{}" : INVALID);
                EntityExchangeResult<String> r = this.client.method(HttpMethod.valueOf(op.method())).uri(WritesRequireAPermissionTest.concrete(op.path()))
                        .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                        .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                        .contentType(MediaType.parseMediaType(op.contentType())).bodyValue(body)
                        .exchange().expectBody(String.class).returnResult();
                int status = r.getStatus().value();
                report.add(op.key() + "\t" + variant + "\t" + status);
                if (status / 100 != 5 && op.path().contains("{")) {
                    // same call on NONEXISTENT ids: a different status is an existence oracle
                    String unknown = op.path().replaceAll("\\{[^}]+}", "missing-" + java.util.UUID.randomUUID());
                    int other = this.client.method(HttpMethod.valueOf(op.method())).uri("/api/v1" + unknown)
                            .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                            .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                            .contentType(MediaType.parseMediaType(op.contentType())).bodyValue(body)
                            .exchange().expectBody(String.class).returnResult().getStatus().value();
                    report.add(op.key() + "\t" + variant + "-missing\t" + other);
                    if (other != status && (status == 400 || other == 400)) {
                        // is the resource READABLE by carole anyway? then the 400 reveals nothing more
                        int read = this.client.get().uri(WritesRequireAPermissionTest.concrete(op.path()))
                                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                                .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")))
                                .exchange().expectBody(String.class).returnResult().getStatus().value();
                        report.add(op.key() + "\tGET\t" + read);
                        if (read / 100 != 2) {
                            observed.merge(op.key(), variant, (a, b) -> a + "," + b);
                        }
                    }
                }
            }
        }
        Files.writeString(Path.of("target/permission-before-validation.tsv"), String.join("\n", report) + "\n");

        Map<String, String> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INVENTORY)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    String[] f = line.split("\t");
                    expected.put(f[0], f[1]);
                }
            }
        }
        List<String> news = new ArrayList<>();
        observed.forEach((k, v) -> {
            if (!v.equals(expected.get(k))) {
                news.add(k + " → 400 (" + v + ")");
            }
        });
        List<String> gone = new ArrayList<>();
        expected.forEach((k, v) -> {
            if (!v.equals(observed.get(k))) {
                gone.add(k + " (expected '" + v + "', observed '" + observed.getOrDefault(k, "never 400") + "')");
            }
        });
        assertThat(report).as("calls").hasSizeGreaterThan(100);
        assertThat(news).as("existence oracles through validation, absent from " + INVENTORY).isEmpty();
        assertThat(gone).as("lines of " + INVENTORY + " that are no longer observed: remove them").isEmpty();
    }

    /** The sweep above leaves multipart routes out. An organization of its own: with storage, and with none. */
    @Test
    @DisplayName("the banner of a project: who may read it but not edit it gets a 403, whatever the body")
    void bannerUploadJudgesTheRightFirst() {
        for (String storage : new String[]{"{\"projects-blob-storage-type\":\"s3\",\"projects-blob-storage-bucket\":\"b\"}", "{}"}) {
            String id = "c7-banner-" + java.util.UUID.randomUUID().toString().substring(0, 8);
            FullContext.sql(
                    "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values ('"
                            + id + "', 'standard', '" + id + "', '" + id + "-realm', 'free', 't@graal.test', '', '" + storage + "', now(), now())",
                    "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                            + id + "', '" + id + "', 'sub-reader', 'reader', '***************', 'r@graal.test', false, now(), now())",
                    "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values ('"
                            + id + "', '" + id + "', 'P', 'p', 'user', now(), now(), false, false, '#0a0a0a', '" + id + "')",
                    "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values ('"
                            + id + "', '" + id + "', '0000-0000-0000-0007', '" + id + "', 'user', '" + id + "', 'project', now(), now())");
            try {
                String reader = FullContext.userToken(id + "-realm", "sub-reader");
                String project = "/api/v1/projects/" + id;
                this.client.get().uri(project).header("X-Tenant", id).header("Authorization", "Bearer " + reader)
                        .exchange().expectStatus().isOk();

                for (String type : new String[]{"application/json", "text/plain", "multipart/form-data", "multipart/form-data; boundary=x"}) {
                    EntityExchangeResult<String> answer = this.client.post().uri(project + "/banner")
                            .header("X-Tenant", id).header("Authorization", "Bearer " + reader)
                            .header("Content-Type", type).bodyValue("{}".getBytes(StandardCharsets.UTF_8))
                            .exchange().expectBody(String.class).returnResult();

                    assertThat(answer.getStatus().value()).as("%s, storage %s: %s", type, storage, answer.getResponseBody()).isEqualTo(403);
                }
            } finally {
                for (String table : new String[]{"s_iam.role_assignment", "s_system.project", "s_iam.\"user\""}) {
                    FullContext.sql("delete from " + table + " where tenant_id = '" + id + "'");
                }
                FullContext.sql("delete from s_tenant.tenant where id = '" + id + "'");
            }
        }
    }
}
