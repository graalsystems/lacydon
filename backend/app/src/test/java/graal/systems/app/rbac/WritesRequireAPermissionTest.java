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
import org.springframework.test.web.reactive.server.WebTestClient;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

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
 * The safety net for writes (2026-10-03): EVERY write operation of the contract (POST, PUT, PATCH, DELETE),
 * called by a user of the tenant WITHOUT any assignment, must return 403 (permission refused) or
 * 404 (anti-oracle) — never 2xx (a write that nothing guarded), never 500.
 *
 * <p>It would have caught in one go the five holes found one by one on 2026-10-03 (groups, users,
 * identities, applications, runtime catalog). The path ids designate REAL resources of the harness
 * when it has one (a 404 on a made-up id proves nothing), otherwise a UUID.</p>
 *
 * <p>The intended exceptions are frozen in {@code rbac/writes-without-permission.tsv}, one per line,
 * commented; the list can only shrink.</p>
 */
class WritesRequireAPermissionTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;

    /** The harness's real ids, by path parameter name. */
    static final Map<String, String> REAL = Map.ofEntries(
            Map.entry("tenantId", TENANT_A),
            Map.entry("projectId", "c7-project-a"), Map.entry("project_id", "c7-project-a"),
            Map.entry("userId", "c7-user-a"), Map.entry("user_id", "c7-user-a"),
            Map.entry("identityId", FullContext.IDENTITY_A));

    /**
     * A plausible body for any creation: the fields that writes require most often.
     * Jackson 3 ignores unknown fields: each operation takes what it reads from it. Without it, most
     * creations failed validation (or returned 500 on a {@code bind(name, null)} evaluated
     * before the permission check), and the sweep proved nothing.
     */
    static final String PLAUSIBLE = """
            {"name":"sweep","description":"sweep","title":"sweep","subject":"sweep","content":"sweep",
             "email":"sweep@graal.test","username":"sweep","password":"sweep-1234","scope":"user","type":"user",
             "term":"sweep","provider":"stripe","product_reference":"sweep",
             "resource_type":"project","resource_id":"c7-project-a","role_id":"0000-0000-0000-0001",
             "principal_type":"user","principal_id":"c7-user-c","labels":{},"metadata":{},"requests":[]}""";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        List<String> errors = RealResources.seed();
        if (!errors.isEmpty()) {
            System.out.println("SWEEP-FIXTURE " + errors);
        }
    }

    @AfterAll
    static void purge() throws Exception {
        assertThat(RealResources.purge()).as("sweep rows not removed").isEmpty();
    }

    record Operation(String method, String path, String contentType, String accept, boolean hasBody, String query) {
        String key() {
            return this.method + " " + this.path;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Operation> writes() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = WritesRequireAPermissionTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        List<Operation> ops = new ArrayList<>();
        ((Map<String, Object>) merged.get("paths")).forEach((path, item) -> ((Map<String, Object>) item).forEach((method, raw) -> {
            if (!List.of("post", "put", "patch", "delete").contains(method) || !(raw instanceof Map<?, ?> op)) {
                return;
            }
            String contentType = null;
            if (op.get("requestBody") instanceof Map<?, ?> body && body.get("content") instanceof Map<?, ?> content && !content.isEmpty()) {
                contentType = String.valueOf(content.keySet().iterator().next());
            }
            String accept = "*/*";
            // a DELETE names what it deletes in its query string
            String query = "delete".equals(method) ? requiredQuery(merged, (Map<String, Object>) item, op) : "";
            if (op.get("responses") instanceof Map<?, ?> responses) {
                for (Map.Entry<?, ?> e : responses.entrySet()) {
                    String code = String.valueOf(e.getKey());
                    if (code.startsWith("2") && e.getValue() instanceof Map<?, ?> r && r.get("content") instanceof Map<?, ?> c && !c.isEmpty()) {
                        accept = String.valueOf(c.keySet().iterator().next());
                        break;
                    }
                }
            }
            ops.add(new Operation(method.toUpperCase(), path, contentType, accept, contentType != null, query));
        }));
        return ops;
    }

    /**
     * The REQUIRED query parameters of an operation, as {@code name=value&…}, the value taken from the schema so that
     * it parses. Routes are matched on them
     * ({@code DELETE /data?path=…}): without them the request fell into the contract fallback, whose 501 reads like a
     * feature switched off, and the route was never called (the data lake had no permission check).
     */
    static String requiredQuery(Map<String, Object> contract, Map<String, Object> pathItem, Map<?, ?> operation) {
        java.util.LinkedHashSet<String> query = new java.util.LinkedHashSet<>();
        for (Object declared : java.util.Arrays.asList(pathItem.get("parameters"), operation.get("parameters"))) {
            if (!(declared instanceof List<?> parameters)) {
                continue;
            }
            for (Object raw : parameters) {
                Object parameter = raw;
                // a parameter of the same document; those of another file are not query parameters the routes match on
                if (parameter instanceof Map<?, ?> m && String.valueOf(m.get("$ref")).startsWith("#/")) {
                    Object target = contract;
                    for (String step : String.valueOf(m.get("$ref")).substring(2).split("/")) {
                        target = ((Map<?, ?>) target).get(step);
                    }
                    parameter = target;
                }
                if (parameter instanceof Map<?, ?> p && "query".equals(p.get("in")) && Boolean.TRUE.equals(p.get("required"))) {
                    query.add(p.get("name") + "=" + sample(p.get("schema")));
                }
            }
        }
        return String.join("&", query);
    }

    private static String sample(Object schema) {
        if (!(schema instanceof Map<?, ?> s)) {
            return "sweep";
        }
        if (s.get("enum") instanceof List<?> values && !values.isEmpty()) {
            return String.valueOf(values.get(0));
        }
        return "integer".equals(s.get("type")) || "number".equals(s.get("type")) ? "1" : "sweep";
    }

    static String withQuery(String uri, String query) {
        return query.isEmpty() ? uri : uri + (uri.contains("?") ? "&" : "?") + query;
    }

    static String concrete(String path) {
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([^}]+)}").matcher(path);
        while (m.find()) {
            String param = m.group(1);
            String id = REAL.containsKey(param) ? REAL.get(param)
                    : RealResources.TARGETS.containsKey(param) ? RealResources.TARGETS.get(param).id()
                    : "00000000-0000-4000-8000-0000000000aa";
            m.appendReplacement(out, id);
        }
        m.appendTail(out);
        return "/api/v1" + out;
    }

    record Reply(int status, String code) {
    }

    private int call(Operation op, String token) {
        return reply(op, token).status();
    }

    private Reply reply(Operation op, String token) {
        WebTestClient.RequestBodySpec spec = this.client.method(HttpMethod.valueOf(op.method())).uri(withQuery(concrete(op.path()), op.query()))
                .header("X-Tenant", TENANT_A)
                .header("Authorization", "Bearer " + token)
                // an upload route matches on `Accept: multipart/form-data`: */* reaches it when no 2xx body is declared
                .accept(!"*/*".equals(op.accept()) ? MediaType.parseMediaType(op.accept())
                        : String.valueOf(op.contentType()).startsWith("multipart/") ? MediaType.ALL : MediaType.APPLICATION_JSON);
        EntityExchangeResult<String> result;
        if (op.hasBody()) {
            String type = op.contentType();
            String body = "PATCH".equals(op.method()) ? "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"sweep\"}]" : PLAUSIBLE;
            if (type.startsWith("multipart/")) {
                org.springframework.http.client.MultipartBodyBuilder multipart = new org.springframework.http.client.MultipartBodyBuilder();
                multipart.part("file", "x".getBytes(StandardCharsets.UTF_8)).filename("x.txt").contentType(MediaType.TEXT_PLAIN);
                result = spec.contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(org.springframework.web.reactive.function.BodyInserters.fromMultipartData(multipart.build()))
                        .exchange().expectBody(String.class).returnResult();
            } else {
                result = spec.contentType(MediaType.parseMediaType(type)).bodyValue(body).exchange().expectBody(String.class).returnResult();
            }
        } else {
            result = spec.exchange().expectBody(String.class).returnResult();
        }
        String body = result.getResponseBody() == null ? "" : result.getResponseBody();
        java.util.regex.Matcher code = java.util.regex.Pattern.compile("\"code\"\\s*:\\s*\"([A-Z_a-z.\\-/]+)\"").matcher(body);
        return new Reply(result.getStatus().value(), code.find() ? code.group(1) : "");
    }

    /**
     * The positive counterpart of the "Tenant Administrator" checks added by this sweep (firewall
     * rules, payment methods, tickets): without it, the guard below would be green on a
     * function closed to everyone.
     */
    static final List<String> TENANT_ADMIN_WRITES = List.of(
            "PATCH /firewall/rules/{ruleId}", "PATCH /tickets/{ticketId}", "PATCH /paymentmethods/{paymentMethodId}",
            "DELETE /firewall/rules/{ruleId}", "DELETE /tickets/{ticketId}", "DELETE /paymentmethods/{paymentMethodId}");

    @Test
    @DisplayName("the Tenant Administrator still writes where the sweep closed access (rules, payment methods, tickets)")
    void theTenantAdministratorStillWrites() throws Exception {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        Map<String, Operation> byKey = new java.util.HashMap<>();
        writes().forEach(op -> byKey.put(op.key(), op));
        List<String> failures = new ArrayList<>();
        try {
            for (String key : TENANT_ADMIN_WRITES) {
                Operation op = byKey.get(key);
                if (op == null) {
                    failures.add(key + ": absent from the contract");
                    continue;
                }
                Reply reply = reply(op, alice);
                if (reply.status() / 100 != 2) {
                    failures.add(key + " → " + reply.status() + " " + reply.code());
                }
            }
        } finally {
            RealResources.reseed();
        }
        assertThat(failures).as("Tenant Administrator writes refused").isEmpty();
    }

    @Test
    @DisplayName("no write succeeds for a user without an assignment: 403, 404 or 501, except for the inventoried exceptions")
    void noWriteSucceedsWithoutAPermission() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, Integer> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("rbac/writes-without-permission.tsv")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    String[] cells = line.split("\t");
                    expected.put(cells[0].trim(), Integer.valueOf(cells[1].trim()));
                }
            }
        }
        // Deletions last: otherwise a PATCH targets an already deleted resource (404, nothing proven).
        List<Operation> ordered = new ArrayList<>(writes());
        ordered.sort(java.util.Comparator.comparing((Operation op) -> "DELETE".equals(op.method())));
        List<String> violations = new ArrayList<>();
        StringBuilder report = new StringBuilder();
        for (Operation op : ordered) {
            Reply r = reply(op, carole);
            report.append(r.status()).append('\t').append(op.key()).append('\t').append(r.code()).append('\n');
            Integer exception = expected.remove(op.key());
            if (exception != null) {
                if (exception != r.status()) {
                    violations.add(op.key() + ": inventoried at " + exception + ", returns " + r.status() + " " + r.code() + " — update the inventory (it can only shrink)");
                }
            } else if (r.status() != 403 && r.status() != 404 && r.status() != 501) {
                violations.add(op.key() + ": " + r.status() + " " + r.code());
            }
        }
        Files.writeString(Path.of("target/rbac-writes.tsv"), report.toString());
        assertThat(expected.keySet()).as("inventory lines without an operation in the contract").isEmpty();
        assertThat(violations).as("writes by a user without an assignment (see target/rbac-writes.tsv)").isEmpty();
    }
}
