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
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.BodyInserters;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The sweep of {@link WritesRequireAPermissionTest}, replayed by someone who READS: that one calls with a person who
 * holds nothing, so a write that only asks for the right to read passes it. Here the caller is a Project Reader of the
 * project the resources belong to ("read their project without changing anything", roles-and-permissions.md).
 *
 * <p>Same rule: 403, 404 or 501, except what a person without any role can already do
 * ({@code rbac/writes-without-permission.tsv}) and what reading adds to it ({@code rbac/writes-by-a-reader.tsv}), one
 * line and one reason each; both lists can only shrink.</p>
 */
class ReadersWriteNothingTest extends FullContextTest {

    static final List<String> INVENTORIES = List.of("rbac/writes-without-permission.tsv", "rbac/writes-by-a-reader.tsv");
    private static final String TENANT = FullContext.TENANT_A;
    private static final String PROJECT = "c7-project-a";
    private static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]+)\"");

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
        FullContext.sql(
                person("reader"), person("member"), person("contributor"),
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        // Project Reader, Tenant Member (reads every project of the organization), Project Contributor
                        + "('rw-ra-reader', '" + TENANT + "', '0000-0000-0000-0007', 'rw-reader', 'user', '" + PROJECT + "', 'project', now(), now()), "
                        + "('rw-ra-member', '" + TENANT + "', '0000-0000-0000-0003', 'rw-member', 'user', '" + TENANT + "', 'tenant', now(), now()), "
                        + "('rw-ra-contributor', '" + TENANT + "', '0000-0000-0000-0005', 'rw-contributor', 'user', '" + PROJECT + "', 'project', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.instance_type(id, cpus, family, generation, gpus, memory, storage) values "
                        + "('rw-s', 1, 'rw', 1, 0, '2048MB', '10240MB') on conflict do nothing");
    }

    private static String person(String name) {
        return "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                + "('rw-" + name + "', '" + TENANT + "', 'sub-rw-" + name + "', 'rw-" + name + "', 'xxxxxxxx', 'rw-" + name
                + "@graal.test', false, now(), now()) on conflict do nothing";
    }

    @AfterAll
    static void purge() throws Exception {
        FullContext.sql(
                "delete from s_iam.role_assignment where principal_id like 'rw-%' or resource_id in (select id from s_system.job where owner like 'rw-%')",
                "delete from s_system.job where owner like 'rw-%'",
                "delete from s_system.graph where owner like 'rw-%'",
                "delete from s_iam.\"user\" where id like 'rw-%'",
                "delete from s_system.instance_type where id = 'rw-s'");
        RealResources.purge();
    }

    private EntityExchangeResult<String> replay(WritesRequireAPermissionTest.Operation op, String token) {
        var spec = this.client.method(HttpMethod.valueOf(op.method()))
                .uri(WritesRequireAPermissionTest.withQuery(WritesRequireAPermissionTest.concrete(op.path()), op.query()))
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .accept("*/*".equals(op.accept()) ? MediaType.ALL : MediaType.parseMediaType(op.accept()));
        if (!op.hasBody()) {
            return spec.exchange().expectBody(String.class).returnResult();
        }
        if (op.contentType().startsWith("multipart/")) {
            MultipartBodyBuilder multipart = new MultipartBodyBuilder();
            multipart.part("file", "x".getBytes(StandardCharsets.UTF_8)).filename("x.txt").contentType(MediaType.TEXT_PLAIN);
            return spec.contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(multipart.build()))
                    .exchange().expectBody(String.class).returnResult();
        }
        return spec.contentType(MediaType.parseMediaType(op.contentType()))
                .bodyValue("PATCH".equals(op.method()) ? "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"sweep\"}]"
                        : WritesRequireAPermissionTest.PLAUSIBLE)
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("no write succeeds for a Project Reader: 403, 404 or 501, except for the inventoried exceptions")
    void noWriteSucceedsForAReader() throws Exception {
        String reader = FullContext.userToken(FullContext.REALM_A, "sub-rw-reader");
        Map<String, Integer> expected = new LinkedHashMap<>();
        for (String inventory : INVENTORIES) {
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(inventory)) {
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                    if (!line.isBlank() && !line.startsWith("#")) {
                        String[] cells = line.split("\t");
                        assertThat(expected.put(cells[0].trim(), Integer.valueOf(cells[1].trim()))).as("%s twice", cells[0]).isNull();
                    }
                }
            }
        }
        List<WritesRequireAPermissionTest.Operation> ordered = new ArrayList<>(WritesRequireAPermissionTest.writes());
        ordered.sort(Comparator.comparing(op -> "DELETE".equals(op.method())));
        List<String> violations = new ArrayList<>();
        StringBuilder report = new StringBuilder();
        for (WritesRequireAPermissionTest.Operation op : ordered) {
            EntityExchangeResult<String> r = replay(op, reader);
            int status = r.getStatus().value();
            Matcher code = CODE.matcher(r.getResponseBody() == null ? "" : r.getResponseBody());
            String answer = status + (code.find() ? " " + code.group(1) : "");
            report.append(op.key()).append('\t').append(answer).append('\n');
            Integer exception = expected.remove(op.key());
            if (exception != null) {
                if (exception != status) {
                    violations.add(op.key() + ": inventoried at " + exception + ", returns " + answer + " — update the inventory (it can only shrink)");
                }
            } else if (status != 403 && status != 404 && status != 501) {
                violations.add(op.key() + ": " + answer);
            }
        }
        Files.writeString(Path.of("target/rbac-writes-by-a-reader.tsv"), report.toString());
        assertThat(expected.keySet()).as("inventory lines without an operation in the contract").isEmpty();
        assertThat(violations).as("writes by a Project Reader (see target/rbac-writes-by-a-reader.tsv)").isEmpty();
    }

    private EntityExchangeResult<String> createJob(String who, String project, String name, String key) {
        var spec = this.client.post().uri("/api/v1/projects/" + project + "/jobs")
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-rw-" + who))
                .accept(JOB).contentType(JOB);
        return (key == null ? spec : spec.header("Idempotency-Key", key))
                .bodyValue("{\"name\":\"" + name + "\",\"options\":{\"type\":\"bash\",\"instance_type\":\"rw-s\",\"lines\":[\"env\"]}}")
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("creating a job writes into the project: whoever only reads it is refused, whoever may edit it creates the job")
    void aReaderCreatesNoJob() {
        for (String who : List.of("reader", "member")) {
            for (String key : new String[]{null, UUID.randomUUID().toString()}) {
                String name = "rw-" + UUID.randomUUID();
                EntityExchangeResult<String> refused = createJob(who, PROJECT, name, key);
                assertThat(refused.getStatus().value()).as("%s, key %s: %s", who, key, refused.getResponseBody()).isEqualTo(403);
                assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + name + "'")).isEqualTo("0");
            }
        }
        for (String key : new String[]{null, UUID.randomUUID().toString()}) {
            String name = "rw-" + UUID.randomUUID();
            EntityExchangeResult<String> created = createJob("contributor", PROJECT, name, key);
            assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
            assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + name + "'")).isEqualTo("1");
        }
    }

    @Test
    @DisplayName("the refusal does not tell a project that exists from one that does not")
    void theRefusalIsNoOracle() {
        EntityExchangeResult<String> elsewhere = createJob("contributor", "c7-project-b", "rw-elsewhere", null);
        EntityExchangeResult<String> nowhere = createJob("contributor", "rw-no-such-project", "rw-nowhere", null);
        assertThat(nowhere.getStatus().value()).isEqualTo(elsewhere.getStatus().value()).isEqualTo(403);
    }
}
