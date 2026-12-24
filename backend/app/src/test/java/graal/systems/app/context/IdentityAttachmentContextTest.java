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
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Naming an identity on a workload is acting as it: every body that names one asks for {@code /identity/use} on it,
 * and {@code /tenant/admin} on top when the identity administers the tenant.
 */
class IdentityAttachmentContextTest extends FullContextTest {

    static final String TENANT = FullContext.TENANT_A;
    static final String PROJECT = "c7-project-a";
    static final String REFUSAL = "IDENTITY_NOT_USABLE";
    static final String BUILDER_ROLE = "c8-builder-role";
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private String run;
    private String job;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.run = UUID.randomUUID().toString().substring(0, 8);
        // may create and edit every workload of the tenant, and holds nothing on identities
        FullContext.sql("insert into s_iam.role(id, type, name, description, created, updated, metadata) values ('" + BUILDER_ROLE
                + "', 'internal', 'c8 builder', 'test', now(), now(), '{}') on conflict do nothing");
        for (String permission : new String[]{"/job/*", "/workflow/*", "/stream/*", "/datawarehouse/*", "/bridge/*", "/project/*", "/run/*"}) {
            FullContext.sql("insert into s_iam.permission(id, role_id, permission) values ('c8" + permission.replace("/", "-").replace("*", "all")
                    + "', '" + BUILDER_ROLE + "', '" + permission + "') on conflict do nothing");
        }
        user("builder");
        assign("builder", BUILDER_ROLE, "user", TENANT, "tenant");
        user("privileged");
        assign("privileged", BUILDER_ROLE, "user", TENANT, "tenant");
        assign("privileged", "0000-0000-0000-0002", "user", TENANT, "tenant");
        identity("plain");
        identity("granted");
        identity("admin");
        assign("admin", "0000-0000-0000-0001", "client", TENANT, "tenant");
        // Identity User on one identity
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                + "created, updated) values ('ra-use-" + this.run + "', '" + TENANT + "', '0000-0000-0000-0051', '" + id("builder")
                + "', 'user', '" + id("granted") + "', 'identity', now(), now())");
        this.job = id("step");
        FullContext.sql("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, "
                + "labels, name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, "
                + "is_continuous) values ('" + this.job + "', '" + id("plain") + "', 'user', '" + TENANT + "', '" + PROJECT
                + "', now(), 'step', 0, '{}', '{}', '" + this.job + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), "
                + "'c7-user-a', false)");
    }

    private String id(String name) {
        return "c8-" + name + "-" + this.run;
    }

    private void user(String name) {
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values ('"
                + id(name) + "', '" + TENANT + "', 'sub-" + id(name) + "', '" + id(name) + "', '***************', '" + id(name)
                + "@graal.test', false, now(), now())");
    }

    private void identity(String name) {
        FullContext.sql("insert into s_iam.identity(id, tenant_id, type, name, description, secret, created, updated, labels, metadata, locked) "
                + "values ('" + id(name) + "', '" + TENANT + "', 'internal', '" + id(name) + "', 'd', 'x', now(), now(), '{}', '{}', false)");
    }

    private void assign(String principal, String role, String type, String resource, String resourceType) {
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, "
                + "created, updated) values ('ra-" + UUID.randomUUID() + "', '" + TENANT + "', '" + role + "', '" + id(principal) + "', '"
                + type + "', '" + resource + "', '" + resourceType + "', now(), now())");
    }

    private EntityExchangeResult<String> call(String who, HttpMethod method, String uri, MediaType type, String body) {
        String token = "alice".equals(who) ? FullContext.userToken(FullContext.REALM_A, "sub-a")
                : FullContext.userToken(FullContext.REALM_A, "sub-" + id(who));
        return this.client.method(method).uri("/api/v1" + uri).accept(MediaType.ALL).contentType(type)
                .header("X-Tenant", TENANT).header("Authorization", "Bearer " + token)
                .bodyValue(body).exchange().expectBody(String.class).returnResult();
    }

    private static MediaType graal(String resource) {
        return MediaType.parseMediaType("application/vnd.graal.systems.v1." + resource + "+json");
    }

    private String jobBody(String name, String identity) {
        return "{\"name\":\"" + name + "\",\"identity_id\":\"" + identity + "\",\"options\":{\"type\":\"bash\",\"lines\":[\"date\"],"
                + "\"instance_type\":\"Standard_Development_D1_v1\"}}";
    }

    private String workflowBody(String name, String identity) {
        return "{\"name\":\"" + name + "\",\"description\":\"d\",\"identity_id\":\"" + identity + "\",\"tasks\":[{\"type\":\"job\",\"name\":\"a\","
                + "\"ref\":\"" + this.job + "\",\"depends\":[]}]}";
    }

    private String warehouseBody(String name, String identity) {
        return "{\"name\":\"" + name + "\",\"type\":\"external\",\"identity_id\":\"" + identity + "\",\"username\":\"u\",\"password\":\"xxxxxxxx\","
                + "\"options\":{\"type\":\"postgresql\",\"host\":\"db.graal.test\",\"port\":5432,\"database\":\"d\"}}";
    }

    /** One request per operation of the contract whose body names an identity. */
    private Map<String, BiFunction<String, String, EntityExchangeResult<String>>> proofs() {
        String name = id("w");
        return Map.of(
                "POST /projects/{projectId}/jobs", (who, identity) -> call(who, HttpMethod.POST, "/projects/" + PROJECT + "/jobs",
                        graal("job"), jobBody(name + "-j", identity)),
                "PUT /projects/{projectId}/apply/jobs/{name}", (who, identity) -> call(who, HttpMethod.PUT,
                        "/projects/" + PROJECT + "/apply/jobs/" + name + "-aj", MediaType.APPLICATION_JSON, jobBody(name + "-aj", identity)),
                "POST /projects/{projectId}/workflows", (who, identity) -> call(who, HttpMethod.POST, "/projects/" + PROJECT + "/workflows",
                        graal("workflow"), workflowBody(name + "-f", identity)),
                "PUT /projects/{projectId}/apply/workflows/{name}", (who, identity) -> call(who, HttpMethod.PUT,
                        "/projects/" + PROJECT + "/apply/workflows/" + name + "-af", MediaType.APPLICATION_JSON,
                        workflowBody(name + "-af", identity)),
                "POST /projects/{projectId}/imports/oozie", (who, identity) -> call(who, HttpMethod.POST,
                        "/projects/" + PROJECT + "/imports/oozie", MediaType.APPLICATION_JSON,
                        "{\"workflow_xml\":\"<workflow-app xmlns=\\\"uri:oozie:workflow:0.5\\\" name=\\\"w\\\"><start to=\\\"a\\\"/>"
                                + "<action name=\\\"a\\\"><shell xmlns=\\\"uri:oozie:shell-action:0.3\\\"><exec>date</exec></shell>"
                                + "<ok to=\\\"e\\\"/><error to=\\\"e\\\"/></action><end name=\\\"e\\\"/></workflow-app>\",\"name_prefix\":\""
                                + name + "-oz\",\"instance_type\":\"Standard_Development_D1_v1\",\"identity_id\":\"" + identity
                                + "\",\"dry_run\":false}"),
                "POST /streams", (who, identity) -> call(who, HttpMethod.POST, "/streams", graal("stream"),
                        "{\"name\":\"" + name + "-s\",\"type\":\"external\",\"identity_id\":\"" + identity
                                + "\",\"options\":{\"type\":\"kafka\"}}"),
                "POST /datawarehouses", (who, identity) -> call(who, HttpMethod.POST, "/datawarehouses", graal("datawarehouse"),
                        warehouseBody(name + "-d", identity)));
    }

    /** Bodies that name an identity and give nothing of it. */
    private static final Map<String, String> GIVES_NOTHING = Map.of(
            "POST /projects/{projectId}/workflows/validate", "judges a definition: nothing is stored, nothing runs");

    @Test
    @DisplayName("every body of the contract that names an identity is refused without /identity/use, or listed with its reason")
    void everyBodyThatNamesAnIdentity() throws Exception {
        Set<String> known = new TreeSet<>(proofs().keySet());
        known.addAll(GIVES_NOTHING.keySet());
        assertThat(bodiesWithAnIdentity()).containsExactlyElementsOf(known);
        proofs().forEach((operation, request) -> {
            EntityExchangeResult<String> refused = request.apply("builder", id("plain"));
            assertThat(refused.getStatus().value()).as("%s: %s", operation, refused.getResponseBody()).isEqualTo(400);
            assertThat(refused.getResponseBody()).as(operation).contains(REFUSAL);
            EntityExchangeResult<String> granted = request.apply("builder", id("granted"));
            assertThat(String.valueOf(granted.getResponseBody())).as("%s with Identity User", operation).doesNotContain(REFUSAL);
        });
    }

    @Test
    @DisplayName("an identity that administers the tenant takes /tenant/admin to attach, on top of /identity/use")
    void anAdministratorIdentity() {
        proofs().forEach((operation, request) -> {
            EntityExchangeResult<String> refused = request.apply("privileged", id("admin"));
            assertThat(refused.getStatus().value()).as("%s: %s", operation, refused.getResponseBody()).isEqualTo(400);
            assertThat(refused.getResponseBody()).as(operation).contains(REFUSAL);
            assertThat(String.valueOf(request.apply("privileged", id("plain")).getResponseBody())).as("%s, plain identity", operation)
                    .doesNotContain(REFUSAL);
        });
        EntityExchangeResult<String> admin = proofs().get("POST /projects/{projectId}/jobs").apply("alice", id("admin"));
        assertThat(admin.getStatus().is2xxSuccessful()).as(admin.getResponseBody()).isTrue();
    }

    @Test
    @DisplayName("a YARN bridge runs under the identity it names: the same rule")
    void aBridge() {
        BiFunction<String, String, EntityExchangeResult<String>> create = (who, identity) -> call(who, HttpMethod.POST, "/bridges",
                graal("bridge"), "{\"name\":\"" + id("b") + who + identity + "\",\"type\":\"yarn\",\"metadata\":{\"identity_id\":\"" + identity
                        + "\",\"project_id\":\"" + PROJECT + "\",\"infrastructure_id\":\"" + FullContext.ADMIN_INFRASTRUCTURE
                        + "\",\"bucket\":\"b\"}}");
        EntityExchangeResult<String> refused = create.apply("privileged", id("admin"));
        assertThat(refused.getResponseBody()).as("%s %s", refused.getStatus(), refused.getResponseBody()).contains(REFUSAL);
        assertThat(String.valueOf(create.apply("privileged", id("plain")).getResponseBody())).doesNotContain(REFUSAL);
    }

    @Test
    @DisplayName("a PATCH that changes the identity of a data warehouse or a job asks for it again")
    void patches() {
        EntityExchangeResult<String> created = call("alice", HttpMethod.POST, "/datawarehouses", graal("datawarehouse"),
                warehouseBody(id("patched"), id("plain")));
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        identity("plain-other");
        String warehouse = FullContext.queryString("select id from s_system.datawarehouse where name = '" + id("patched") + "'");
        for (String[] target : new String[][]{{"builder", "plain-other"}, {"privileged", "admin"}}) {
            EntityExchangeResult<String> patched = call(target[0], HttpMethod.PATCH, "/datawarehouses/" + warehouse, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/identity_id\",\"value\":\"" + id(target[1]) + "\"}]");
            assertThat(patched.getResponseBody()).as("warehouse, %s", target[0]).contains(REFUSAL);
            EntityExchangeResult<String> jobPatched = call(target[0], HttpMethod.PATCH, "/jobs/" + this.job, PATCH,
                    "[{\"op\":\"replace\",\"path\":\"/identity_id\",\"value\":\"" + id(target[1]) + "\"}]");
            assertThat(jobPatched.getResponseBody()).as("job, %s", target[0]).contains(REFUSAL);
        }
        assertThat(FullContext.queryString("select identity_id from s_system.datawarehouse where id = '" + warehouse + "'"))
                .isEqualTo(id("plain"));
        // whoever may edit a workload acts as the identity it already carries
        EntityExchangeResult<String> edited = call("builder", HttpMethod.PATCH, "/datawarehouses/" + warehouse, PATCH,
                "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"edited\"}]");
        assertThat(String.valueOf(edited.getResponseBody())).doesNotContain(REFUSAL);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> bodiesWithAnIdentity() throws Exception {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(Integer.MAX_VALUE);
        options.setMaxAliasesForCollections(10_000);
        Map<String, Object> contract;
        try (InputStream in = IdentityAttachmentContextTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            contract = new Yaml(new SafeConstructor(options)).load(in);
        }
        Set<String> found = new TreeSet<>();
        ((Map<String, Map<String, Object>>) contract.get("paths")).forEach((path, operations) -> operations.forEach((method, operation) -> {
            if (operation instanceof Map<?, ?> described && described.get("requestBody") != null
                    && namesAnIdentity(contract, described.get("requestBody"), new HashSet<>())) {
                found.add(method.toUpperCase(java.util.Locale.ROOT) + " " + path);
            }
        }));
        return found;
    }

    /** Follows {@code $ref}, compositions and discriminators, down to any property called {@code identity_id}. */
    private static boolean namesAnIdentity(Map<String, Object> contract, Object node, Set<String> seen) {
        if (node instanceof List<?> list) {
            return list.stream().anyMatch(item -> namesAnIdentity(contract, item, seen));
        }
        if (node instanceof String text && text.startsWith("#/") && seen.add(text)) {
            Object target = contract;
            for (String part : text.substring(2).split("/")) {
                target = target instanceof Map<?, ?> map ? map.get(part) : null;
            }
            return namesAnIdentity(contract, target, seen);
        }
        if (node instanceof Map<?, ?> map) {
            if (map.get("properties") instanceof Map<?, ?> properties && properties.containsKey("identity_id")) {
                return true;
            }
            return map.values().stream().anyMatch(value -> namesAnIdentity(contract, value, seen));
        }
        return false;
    }
}
