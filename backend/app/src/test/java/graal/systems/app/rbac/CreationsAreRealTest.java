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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "A 2xx on a creation is a row in the database" (2026-10-05) — the counterpart of {@link WritesAreRealTest} for
 * {@code POST}s. Each operation of the contract that declares 201 is called by a Tenant Administrator with the
 * plausible body of the sweep; if it answers 2xx with an {@code id}, that id must exist in a table of the
 * database (searched in all those that have an {@code id} column). A refusal or a validation is not a
 * finding. The intended deviations are in {@code rbac/creations-without-row.tsv}, a list that can only go down.
 */
class CreationsAreRealTest extends FullContextTest {

    static final String INVENTORY = "rbac/creations-without-row.tsv";
    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purge();
    }

    record Creation(String path, String contentType, String accept) {
    }

    @SuppressWarnings("unchecked")
    static List<Creation> creations() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = CreationsAreRealTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        List<Creation> found = new ArrayList<>();
        ((Map<String, Object>) merged.get("paths")).forEach((path, item) -> {
            if (!(((Map<String, Object>) item).get("post") instanceof Map<?, ?> op)) {
                return;
            }
            if (!(op.get("responses") instanceof Map<?, ?> responses) || !responses.containsKey("201") && !responses.containsKey(201)) {
                return;
            }
            String contentType = null;
            if (op.get("requestBody") instanceof Map<?, ?> body && body.get("content") instanceof Map<?, ?> content && !content.isEmpty()) {
                contentType = String.valueOf(content.keySet().iterator().next());
            }
            if (contentType != null && contentType.startsWith("multipart/")) {
                return; // a file upload: the harness has no object storage
            }
            Object created = responses.containsKey("201") ? responses.get("201") : responses.get(201);
            String accept = "application/json";
            if (created instanceof Map<?, ?> r && r.get("content") instanceof Map<?, ?> c && !c.isEmpty()) {
                accept = String.valueOf(c.keySet().iterator().next());
            }
            found.add(new Creation(path, contentType, accept));
        });
        return found;
    }

    private static List<String> tablesWithId() {
        String rows = FullContext.queryString("select string_agg(format('%I.%I', table_schema, table_name), ',') from information_schema.columns "
                + "where column_name = 'id' and table_schema like 's\\_%' and data_type in ('character varying', 'text')");
        return rows == null ? List.of() : List.of(rows.split(","));
    }

    /** The table that carries the row {@code id}, or {@code null}. */
    private static String tableOf(List<String> tables, String id) {
        for (String table : tables) {
            if ("1".equals(FullContext.queryString("select count(*)::text from " + table + " where id = '" + id.replace("'", "''") + "'"))) {
                return table;
            }
        }
        return null;
    }

    /**
     * What the measurement created does not survive: the database is shared by the whole test JVM. Measured on
     * 2026-10-05: without this cleanup, the assignment created by {@code POST /assignments} gave a role to carole
     * (the user WITHOUT assignment of the other guards), and fifteen tests failed.
     */
    private static void forget(String table, String id) {
        String quoted = id.replace("'", "''");
        FullContext.sql("delete from s_iam.role_assignment where resource_id = '" + quoted + "' or principal_id = '" + quoted + "'",
                "delete from " + table + " where id = '" + quoted + "'");
    }

    @Test
    @DisplayName("a creation that answers 2xx with an id has written a row carrying that id")
    void aCreationIsARow() throws Exception {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        List<String> tables = tablesWithId();
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        int measured = 0;
        for (Creation c : creations()) {
            var spec = this.client.method(HttpMethod.POST).uri(WritesRequireAPermissionTest.concrete(c.path()))
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice)
                    .accept(MediaType.parseMediaType(c.accept()));
            EntityExchangeResult<String> r = (c.contentType() == null ? spec
                    : spec.contentType(MediaType.parseMediaType(c.contentType())).bodyValue(WritesRequireAPermissionTest.PLAUSIBLE))
                    .exchange().expectBody(String.class).returnResult();
            int status = r.getStatus().value();
            String body = r.getResponseBody() == null ? "" : r.getResponseBody();
            Matcher id = ID.matcher(body);
            String verdict = "-";
            if (status / 100 == 2) {
                if (id.find()) {
                    measured++;
                    String table = tableOf(tables, id.group(1));
                    verdict = table != null ? "row " + id.group(1) + " (" + table + ")" : "NO ROW for " + id.group(1);
                    if (table != null) {
                        forget(table, id.group(1));
                    }
                    if (verdict.startsWith("NONE")) {
                        observed.put("POST " + c.path(), status + " without a row");
                    }
                } else {
                    verdict = "2xx without an id";
                }
            }
            report.add("POST " + c.path() + "\t" + status + "\t" + verdict);
        }
        Files.writeString(Path.of("target/creations-reelles.tsv"), String.join("\n", report) + "\n");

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
                news.add(k + " → " + v);
            }
        });
        List<String> gone = new ArrayList<>();
        expected.forEach((k, v) -> {
            if (!v.equals(observed.get(k))) {
                gone.add(k + " (expected '" + v + "')");
            }
        });
        System.out.println("CreationsAreRealTest: " + measured + " creations measured out of " + report.size());
        assertThat(measured).as("creations measured (a guard that measures nothing would be green)").isGreaterThan(5);
        assertThat(news).as("2xx creations without a row, absent from " + INVENTORY).isEmpty();
        assertThat(gone).as("lines of " + INVENTORY + " that are no longer observed: remove them").isEmpty();
    }
}
