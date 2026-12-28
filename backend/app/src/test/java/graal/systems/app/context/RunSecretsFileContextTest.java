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

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code unseal.properties} holds the values of a job's secrets: the init container of a run asks for it under the
 * identity of the job, and nobody else gets it, whatever they may read.
 */
class RunSecretsFileContextTest extends FullContextTest {

    static final String TENANT = FullContext.TENANT_A;
    static final String VALUE = "s3cr3t-of-the-job";
    static final String MEMBER = "0000-0000-0000-0003";
    /** A cluster nobody reaches: the file is made by the API, not read from a pod. */
    static final String KUBECONFIG = "base64:" + Base64.getEncoder().encodeToString("""
            {"apiVersion":"v1","kind":"Config","current-context":"c","clusters":[{"name":"c","cluster":{"server":"https://127.0.0.1:1"}}],
             "contexts":[{"name":"c","context":{"cluster":"c","user":"u"}}],"users":[{"name":"u","user":{"token":"xxxxxxxx"}}]}
            """.getBytes(StandardCharsets.UTF_8));

    private final String n = UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        FullContext.sql(
                "insert into s_system.infrastructure(id, tenant_id, type, location, country, name, description, target, labels, created, updated, "
                        + "allowed_instance_types, metadata, locked) values ('" + id("infra") + "', '" + TENANT + "', 'private', 'l', 'FR', '"
                        + id("infra") + "', 'd', '{\"type\":\"kubernetes\",\"mode\":\"kubeconfig\",\"namespace\":\"n\",\"kubeconfig\":\"" + KUBECONFIG + "\"}', '{}', now(), now(), '[]', '{}', false)",
                "insert into s_system.secret(id, tenant_id, name, data, created, updated, labels) values ('" + id("secret") + "', '" + TENANT
                        + "', 'PG_PASSWORD', '" + VALUE + "', now(), now(), '{}')");
        identity("runner");
        identity("other");
        FullContext.sql(
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, name, "
                        + "notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values ('"
                        + id("job") + "', '" + id("runner") + "', 'user', '" + TENANT + "', 'c7-project-a', now(), 'd', 0, '{}', '{}', '" + id("job")
                        + "', '{}', '[]', '[\"" + id("secret") + "\"]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                "insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, created, description, is_continuous, metadata, name, "
                        + "owner, status, parameters, updated) values ('" + id("run") + "', '" + TENANT + "', 'c7-project-a', '" + id("job") + "', '"
                        + id("infra") + "', now(), 'd', false, '{}', '" + id("run") + "', 'c7-user-a', 'running', '[]', now())",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('" + id("member")
                        + "', '" + TENANT + "', 'sub-" + id("member") + "', '" + id("member") + "', '***************', '" + id("member")
                        + "@graal.test', false, now(), now())");
        assign("member", MEMBER, "user", TENANT, "tenant");
        assign("other", MEMBER, "client", TENANT, "tenant");
        // What the documentation grants the identity of a job: nothing more.
        assign("runner", "0000-0000-0000-0010", "client", id("job"), "job");
        assign("runner", "0000-0000-0000-0016", "client", id("secret"), "secret");
        assign("runner", "0000-0000-0000-0013", "client", id("infra"), "infrastructure");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_system.run where id = '" + id("run") + "'", "delete from s_system.job where id = '" + id("job") + "'",
                "delete from s_system.secret where id = '" + id("secret") + "'", "delete from s_system.infrastructure where id = '" + id("infra") + "'");
    }

    private String id(String name) {
        return "rsf-" + name + "-" + this.n;
    }

    private void identity(String name) {
        FullContext.sql("insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) "
                + "values ('" + id(name) + "', '" + TENANT + "', 'internal', '" + id(name) + "', 'd', 'x', now(), now(), '{}', '{}', false)");
    }

    private void assign(String principal, String role, String type, String resource, String resourceType) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                + "created, updated) values ('" + UUID.randomUUID() + "', '" + TENANT + "', '" + role + "', '" + id(principal) + "', '"
                + type + "', '" + resource + "', '" + resourceType + "', now(), now())");
    }

    private EntityExchangeResult<String> read(String token) {
        return this.client.get().uri("/api/v1/jobs/" + id("job") + "/runs/" + id("run") + "/files/unseal.properties").accept(MediaType.ALL)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .exchange().expectBody(String.class).returnResult();
    }

    private void refused(String who, String token) {
        EntityExchangeResult<String> answer = read(token);
        assertThat(answer.getStatus().value()).as(who + ": " + answer.getResponseBody()).isEqualTo(403);
        assertThat(answer.getResponseBody()).as(who).doesNotContain(VALUE);
    }

    @Test
    @DisplayName("the identity of the job gets the values its run needs")
    void theIdentityOfTheJobReadsThem() {
        EntityExchangeResult<String> answer = read(FullContext.clientToken(FullContext.REALM_A, id("runner")));
        assertThat(answer.getStatus().value()).as(answer.getResponseBody()).isEqualTo(200);
        assertThat(answer.getResponseBody()).isEqualTo("PG_PASSWORD=" + VALUE + "\n");
    }

    @Test
    @DisplayName("nobody else gets them: a member, an administrator, another identity of the organization")
    void nobodyElseReadsThem() {
        refused("a member", FullContext.userToken(FullContext.REALM_A, "sub-" + id("member")));
        refused("an administrator", FullContext.userToken(FullContext.REALM_A, "sub-a"));
        refused("another identity", FullContext.clientToken(FullContext.REALM_A, id("other")));
    }
}
