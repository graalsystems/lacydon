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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The counterpart of {@link WritesRequireAPermissionTest} for READS (2026-10-05). Each {@code GET} of the contract
 * is called by carole — a user of the tenant WITHOUT any assignment —, on real rows
 * ({@link RealResources}); she must receive 403, 404 (anti-oracle) or 501. Measured on main: she read the
 * tenant's payment methods and invoices, its firewall rules, others' tickets. The INTENDED open reads
 * (her own profile, the runtime catalog…) are in {@code rbac/reads-without-permission.tsv},
 * commented, a list that can only go down.
 */
class ReadsRequireAPermissionTest extends FullContextTest {

    static final String INVENTORY = "rbac/reads-without-permission.tsv";

    private org.springframework.test.web.reactive.server.WebTestClient large;

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        // carole is WITHOUT assignment by definition: an assignment or a group membership left by another
        // test of the same JVM (DataConnectionContextTest made her the owner of a project) would let her read that
        // project, and the sweep would see a leak depending on class order — red in CI, green alone (2026-11-05).
        FullContext.sql("delete from s_iam.role_assignment where principal_id = 'c7-user-c'",
                "delete from s_iam.group_member where user_id = 'c7-user-c'");
        RealResources.reseed();
        this.large = this.client.mutate().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purge();
    }

    record Read(String path, String accept, String query, boolean dataLake) {
        String key() {
            return "GET " + this.path;
        }
    }

    @SuppressWarnings("unchecked")
    static List<Read> reads() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = ReadsRequireAPermissionTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        List<Read> reads = new ArrayList<>();
        Map<String, Object> contract = merged;
        ((Map<String, Object>) merged.get("paths")).forEach((path, item) -> {
            if (!(((Map<String, Object>) item).get("get") instanceof Map<?, ?> op)) {
                return;
            }
            String accept = "application/json";
            if (op.get("responses") instanceof Map<?, ?> responses) {
                for (Map.Entry<?, ?> e : responses.entrySet()) {
                    if (String.valueOf(e.getKey()).startsWith("2") && e.getValue() instanceof Map<?, ?> r
                            && r.get("content") instanceof Map<?, ?> c && !c.isEmpty()) {
                        accept = String.valueOf(c.keySet().iterator().next());
                        break;
                    }
                }
            }
            // a download route is matched on its query (`?download&path=…`): without it, it is never called
            String query = path.contains("?download")
                    ? WritesRequireAPermissionTest.requiredQuery(contract, (Map<String, Object>) item, op) : "";
            reads.add(new Read(path, accept, query, op.get("tags") instanceof List<?> tags && tags.contains("data")));
        });
        return reads;
    }

    /** The identifiers of tenant A resources (fixtures) present in the response; hers excluded. */
    static List<String> leaks(String body) {
        java.util.TreeSet<String> found = new java.util.TreeSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b(bal-[a-z-]+|c7-[a-z0-9-]+)").matcher(body);
        while (m.find()) {
            String id = m.group(1);
            if (!id.equals("c7-user-c") && !id.equals(FullContext.TENANT_A) && !id.startsWith("c7-realm")) {
                found.add(id);
            }
        }
        return new ArrayList<>(found);
    }

    @Test
    @DisplayName("a user without an assignment reads nothing of the tenant apart from the intended open reads")
    void noReadWithoutAPermission() throws Exception {
        String carole = FullContext.userToken(FullContext.REALM_A, "sub-c");
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (Read read : reads()) {
            String uri = WritesRequireAPermissionTest.withQuery(WritesRequireAPermissionTest.concrete(read.path()), read.query());
            String accept = read.accept().replace("*/*", "application/json");
            // 16 MiB: `GET /docs/openapi.json` (D3, 2026-10-27) returns the whole contract (≈ 1.3 MB), beyond the
            // test client's default 256 KiB; reading it without assignment is INTENDED and leaks nothing of the tenant.
            EntityExchangeResult<String> r = this.large.get().uri(uri)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + carole)
                    .accept(MediaType.parseMediaType(accept))
                    .exchange().expectBody(String.class).returnResult();
            int status = r.getStatus().value();
            String body = r.getResponseBody() == null ? "" : r.getResponseBody();
            // A FILTERED list (200, empty) leaks nothing: the leak is a tenant resource in the response.
            List<String> leaked = leaks(body);
            report.add(read.key() + "\t" + status + "\t" + String.join(",", leaked));
            // The inventory key is the status and the PRESENCE of a leak, not the list of ids: the rows left by
            // other tests in the same JVM make it vary (measured on 2026-10-05).
            if (status / 100 == 2 && !leaked.isEmpty()) {
                observed.put(read.key(), status + " leak");
            } else if (read.dataLake() && status == 400 && body.contains("TENANT_CONFIGURATION_ERROR")) {
                // Tenant A has no storage: getting as far as saying so means nothing checked a permission first. On a
                // tenant WITH storage the same request is served (GET /data, the whole lake, was read by any member).
                observed.put(read.key(), "400 past the permission check");
            } else if (status >= 500 && status != 501 && status != 503 && status != 504) {
                observed.put(read.key(), String.valueOf(status));
            }
        }
        Files.writeString(Path.of("target/rbac-reads.tsv"), String.join("\n", report) + "\n");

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
                gone.add(k + " (expected " + v + ", observed " + observed.getOrDefault(k, "403/404/501") + ")");
            }
        });
        assertThat(report).as("reads called").hasSizeGreaterThan(100);
        assertThat(news).as("reads by a user without an assignment, absent from " + INVENTORY).isEmpty();
        assertThat(gone).as("lines of " + INVENTORY + " that are no longer observed: remove them").isEmpty();
    }

    /** The positive counterpart: billing, the firewall and tickets remain readable by the Tenant Administrator. */
    @Test
    @DisplayName("the Tenant Administrator still reads payment methods, invoices, firewall rules and tickets")
    void theTenantAdministratorStillReads() {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        Map<String, String> expected = Map.of(
                "/api/v1/paymentmethods", "bal-payment",
                "/api/v1/invoices", "bal-invoice",
                "/api/v1/firewall/rules", "bal-rule",
                "/api/v1/tickets", "bal-ticket",
                "/api/v1/subscriptions", "bal-subscription");
        List<String> failures = new ArrayList<>();
        expected.forEach((uri, id) -> {
            EntityExchangeResult<String> r = this.client.get().uri(uri)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice)
                    .accept(MediaType.APPLICATION_JSON, MediaType.ALL)
                    .exchange().expectBody(String.class).returnResult();
            String body = r.getResponseBody() == null ? "" : r.getResponseBody();
            if (r.getStatus().value() / 100 != 2 || !body.contains(id)) {
                failures.add(uri + " → " + r.getStatus().value());
            }
        });
        // downloading an invoice is open to them; an invoice without a document has its PDF rendered on
        // demand since 2026-10-10 (L01, ADR 0037): 200 (it was 501 while generation was turned off)
        int download = this.client.get().uri("/api/v1/invoices/bal-invoice?download")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
        if (download != 200) {
            failures.add("/api/v1/invoices/bal-invoice?download → " + download);
        }
        // and the tenant's audit (the harness has no Keycloak: empty list, no error)
        int audit = this.client.get().uri("/api/v1/auditlogs")
                .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult().getStatus().value();
        if (audit != 200) {
            failures.add("/api/v1/auditlogs → " + audit);
        }
        assertThat(failures).as("Tenant Administrator reads refused").isEmpty();
    }
}
