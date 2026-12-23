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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 29, the whole family (2026-10-03): "a success code is a write observed in the database".
 * Every {@code PATCH} and every {@code DELETE} of the contract that designates a resource
 * ({@code …/{id}} at the end of the path) is called by a Tenant Administrator on a REAL row
 * ({@link RealResources}); if it answers 2xx, the database must show it: the {@code PATCH} marker
 * written in the row (where the table has a {@code description} column), the row gone after the
 * {@code DELETE}. And every resource whose {@code tenant_id} allows NULL is replayed on a copy WITHOUT a
 * tenant: a Tenant Administrator must NEVER get a 2xx there — a row without a tenant
 * belongs to the platform (global infrastructure, catalog role…). Measured on 2026-10-03: they could
 * modify and delete the global infrastructure (200 and 202, written). A refusal (403, 404, 501…)
 * is not a finding: only a lying success, or a success on a platform row, is one. The intended gaps are in {@code rbac/writes-without-effect.tsv}, a list that can only shrink.
 */
class WritesAreRealTest extends FullContextTest {

    static final String INVENTORY = "rbac/writes-without-effect.tsv";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purgeGlobals();
        assertThat(RealResources.purge()).as("observation lines not removed").isEmpty();
    }

    record Case(WritesRequireAPermissionTest.Operation op, String table, String id, String variant) {
        String key() {
            return this.op.key() + "\t" + this.variant;
        }
    }

    /** The operations that designate a resource known to {@link RealResources} by their LAST parameter. */
    static List<Case> cases(String method, boolean global) throws Exception {
        List<Case> cases = new ArrayList<>();
        for (WritesRequireAPermissionTest.Operation op : WritesRequireAPermissionTest.writes()) {
            if (!op.method().equals(method) || op.path().contains("?") || !op.path().endsWith("}")) {
                continue;
            }
            String last = op.path().substring(op.path().lastIndexOf('{') + 1, op.path().length() - 1);
            RealResources.Target target = RealResources.TARGETS.get(last);
            if (target == null || WritesRequireAPermissionTest.REAL.containsKey(last)) {
                continue;
            }
            cases.add(new Case(op, target.table(), target.id() + (global ? RealResources.GLOBAL : ""), global ? "without-tenant" : "tenant"));
        }
        return cases;
    }

    private EntityExchangeResult<String> call(Case c, String body) {
        String uri = WritesRequireAPermissionTest.concrete(c.op().path());
        if (c.variant().equals("without-tenant")) {
            int cut = uri.lastIndexOf('/');
            uri = uri.substring(0, cut + 1) + c.id();
        }
        var spec = this.client.method(HttpMethod.valueOf(c.op().method())).uri(uri)
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .accept(MediaType.parseMediaType(c.op().accept().replace("*/*", "application/json")));
        return (body == null ? spec : spec.contentType(MediaType.parseMediaType(c.op().contentType())).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private static boolean hasColumn(String table, String column) {
        String[] parts = table.replace("\"", "").split("\\.");
        return "1".equals(FullContext.queryString("select count(*)::text from information_schema.columns where table_schema = '"
                + parts[0] + "' and table_name = '" + parts[1] + "' and column_name = '" + column + "'"));
    }

    /** The columns the PATCH is allowed to change: the one it names, and the timestamp. */
    static final java.util.Set<String> PATCHED = java.util.Set.of("description", "updated");

    @SuppressWarnings("unchecked")
    private static Map<String, Object> row(String table, String id) {
        String json = FullContext.queryString("select to_jsonb(t)::text from " + table + " t where id = '" + id + "'");
        try {
            return json == null ? Map.of() : new tools.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The columns where a value PRESENT before the PATCH is lost or altered afterwards. An addition is not
     * a loss: a null field made explicit, a default materialized ({@code number_brokers: 1}), {@code null}
     * turned into {@code {}}. Text columns that carry JSON are compared as JSON.
     */
    private static List<String> changedColumns(Map<String, Object> before, Map<String, Object> after) {
        List<String> touched = new ArrayList<>();
        for (Map.Entry<String, Object> e : before.entrySet()) {
            if (!PATCHED.contains(e.getKey()) && lost(json(e.getValue()), json(after.get(e.getKey())))) {
                touched.add(e.getKey());
            }
        }
        java.util.Collections.sort(touched);
        return touched;
    }

    private static Object json(Object value) {
        if (value instanceof String text && (text.startsWith("{") || text.startsWith("["))) {
            try {
                return new tools.jackson.databind.ObjectMapper().readValue(text, Object.class);
            } catch (Exception notJson) {
                return value;
            }
        }
        return value;
    }

    private static boolean absent(Object value) {
        return value == null || (value instanceof Map<?, ?> m && m.isEmpty()) || (value instanceof List<?> l && l.isEmpty());
    }

    /** True if something present in {@code before} is missing or differs in {@code after}. */
    private static boolean lost(Object before, Object after) {
        if (absent(before)) {
            return false;
        }
        if (before instanceof Map<?, ?> b && after instanceof Map<?, ?> a) {
            for (Map.Entry<?, ?> entry : b.entrySet()) {
                if (lost(entry.getValue(), a.get(entry.getKey()))) {
                    return true;
                }
            }
            return false;
        }
        // A plaintext value SEALED on write (ADR 0015) is not lost: that it opens to the same
        // value is checked by a dedicated test (IdentityProviderSecretContextTest).
        if (before instanceof String clear && !clear.startsWith("enc:v") && after instanceof String sealed && sealed.startsWith("enc:v")) {
            return false;
        }
        return !java.util.Objects.equals(before, after);
    }

    private static String count(String table, String id, String marker) {
        String where = "id = '" + id + "'" + (marker == null ? "" : " and to_jsonb(t)::text like '%" + marker + "%'");
        return FullContext.queryString("select count(*)::text from " + table + " t where " + where);
    }

    @Test
    @DisplayName("a PATCH or a DELETE that answers 2xx has changed the database (debt 29, and the copy without a tenant)")
    void aSuccessIsAWriteSeenInTheDatabase() throws Exception {
        RealResources.seedGlobals();
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (boolean global : new boolean[]{false, true}) {
            for (Case c : cases("PATCH", global)) {
                // without a `description` column, the write cannot be observed; the rule "never a 2xx
                // on a row without a tenant", for its part, applies to all tables
                if ((!global && !hasColumn(c.table(), "description")) || "0".equals(count(c.table(), c.id(), null))) {
                    continue;
                }
                String marker = "constat-" + UUID.randomUUID();
                Map<String, Object> before = row(c.table(), c.id());
                EntityExchangeResult<String> r = call(c, "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"" + marker + "\"}]");
                int status = r.getStatus().value();
                boolean written = "1".equals(count(c.table(), c.id(), marker));
                // A PATCH changes ONLY what it names (2026-10-04): any other modified column — a
                // secret erased because it does not survive the JSON round trip — is data loss.
                if (status / 100 == 2 && !global) {
                    Map<String, Object> after = row(c.table(), c.id());
                    List<String> touched = changedColumns(before, after);
                    if (!touched.isEmpty()) {
                        observed.put(c.key() + "\tcolonnes", "changed columns " + touched);
                        touched.forEach(col -> report.add("  " + col + ": " + before.get(col) + " → " + after.get(col)));
                    }
                }
                report.add(c.key() + "\t" + status + "\t" + (written ? "written" : "-"));
                if (status / 100 == 2 && global) {
                    observed.put(c.key(), status + " on a row without a tenant");
                } else if (status / 100 == 2 && !written) {
                    observed.put(c.key(), status + " without a write");
                }
            }
        }
        // deletions last: they remove the rows of the other cases
        for (boolean global : new boolean[]{true, false}) {
            for (Case c : cases("DELETE", global)) {
                if ("0".equals(count(c.table(), c.id(), null))) {
                    continue;
                }
                EntityExchangeResult<String> r = call(c, null);
                int status = r.getStatus().value();
                boolean gone = "0".equals(count(c.table(), c.id(), null));
                report.add(c.key() + "\t" + status + "\t" + (gone ? "deleted" : "-"));
                if (status / 100 == 2 && global) {
                    observed.put(c.key(), status + " on a row without a tenant");
                } else if (status / 100 == 2 && !gone) {
                    observed.put(c.key(), status + " without a deletion");
                }
            }
        }
        Files.writeString(Path.of("target/writes-effet.tsv"), String.join("\n", report) + "\n");

        Map<String, String> expected = new LinkedHashMap<>();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(INVENTORY)) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] f = line.split("\t");
                expected.put(f[0] + "\t" + f[1], f[2]);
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
                gone.add(k + " (expected '" + v + "', observed '" + observed.getOrDefault(k, "write observed or refusal") + "')");
            }
        });
        assertThat(news).as("successes without a write, absent from " + INVENTORY).isEmpty();
        assertThat(gone).as("lines of " + INVENTORY + " that are no longer observed: remove them (the list can only shrink)").isEmpty();
    }
}
