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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One REAL resource of each type in tenant A, owned by alice, for the sweep of writes: a 404 on a
 * made-up id proves nothing — the write could have no permission check at all and fail only because
 * the resource does not exist (that is how graphs, with no check whatsoever, got through). Rows
 * written in SQL, mandatory columns filled in from the schema ({@code information_schema}): when the
 * table changes, the data set follows.
 */
public final class RealResources {

    static final String TENANT_A = FullContext.TENANT_A;

    /** path parameter → (table, id). Several names for the same type (camel and snake). */
    record Target(String table, String id) {
    }

    static final Map<String, Target> TARGETS = new LinkedHashMap<>();

    static {
        put("s_system.job", "bal-job", "jobId", "job_id");
        put("s_system.run", "bal-run", "runId");
        put("s_system.workflow", "bal-workflow", "workflowId", "workflow_id");
        put("s_system.experiment", "bal-experiment", "experimentId", "experiment_id");
        put("s_system.bucket", "bal-bucket", "bucketId");
        put("s_system.datawarehouse", "bal-datawarehouse", "datawarehouseId");
        put("s_iam.\"group\"", "bal-group", "groupId");
        put("s_system.endpoint", "bal-endpoint", "endpointId", "endpoint_id");
        put("s_system.workspace", "bal-workspace", "workspaceId");
        put("s_support.ticket", "bal-ticket", "ticketId");
        put("s_system.device", "bal-device", "deviceId");
        put("s_system.infrastructure", "bal-infrastructure", "infrastructureId");
        put("s_system.secret", "bal-secret", "secretId");
        put("s_system.stream", "bal-stream", "streamId");
        put("s_system.bridge", "bal-bridge", "bridgeId");
        put("s_system.graph", "bal-graph", "graphId");
        put("s_iam.identity_provider", "bal-idp", "identityProviderId");
        put("s_firewall.firewall_rule", "bal-rule", "ruleId");
        put("s_billing.payment_method", "bal-payment", "paymentMethodId");
        put("s_billing.subscription", "bal-subscription", "subscriptionId");
        put("s_billing.invoice", "bal-invoice", "invoiceId");
        put("s_billing.price", "bal-price", "priceId");
        // a usage (billing) attached to the project: without it, reading /usages is only measured if another
        // test in the same JVM left one behind (the parameter is not in the contract: only the insert matters)
        put("s_billing.usage", "bal-usage", "usageId");
        put("s_system.enrollment", "bal-enrollment", "enrollmentId");
        put("s_iam.role", "bal-role", "roleId");
        put("s_iam.role_assignment", "bal-assignment", "assignmentId");
        put("s_iam.application", "bal-application", "applicationId");
        put("s_system.runtime", "bal-runtime", "runtimeId");
        put("s_system.runtime_version", "bal-runtime-version", "versionId");
        put("s_meta.layer", "bal-layer", "layer_name", "name");
        put("s_meta.database", "bal-database", "database_name");
        put("s_meta.table", "bal-table", "table_name");
        put("s_meta.field", "bal-field", "field_name");
        // 2026-10-19: a term of tenant A's glossary
        put("s_meta.glossary_term", "bal-term", "term_id");
        // Orchestration (2026-10-10): a trigger (webhook, target bal-job) and a backfill of bal-job.
        put("s_system.run_trigger", "bal-trigger", "triggerId", "trigger_id");
        put("s_system.backfill", "bal-backfill", "backfillId", "backfill_id");
        // lot L07 (2026-10-10): a data connection of project A
        put("s_system.data_connection", "bal-connection", "connectionId");
        // ADR 0114, lot K2 (2026-11-25): a declared Kerberos realm of tenant A, and an identity of project A that
        // references it (its parameter is not the contract's, {identityId} being taken by IAM: only the insert matters —
        // it makes the realm "in use" and the list of identities non-empty).
        put("s_system.kerberos_realm", "bal-realm", "realmId");
        put("s_system.kerberos_identity", "bal-kidentity", "kerberosIdentityId");
    }

    private static void put(String table, String id, String... params) {
        for (String p : params) {
            TARGETS.put(p, new Target(table, id));
        }
    }

    /** Values forced by column name: the attachments, and the names the route reads (layers…). */
    static final Map<String, String> LINKS = Map.ofEntries(
            Map.entry("tenant_id", TENANT_A), Map.entry("project_id", "c7-project-a"), Map.entry("job_id", "bal-job"),
            Map.entry("workflow_id", "bal-workflow"), Map.entry("experiment_id", "bal-experiment"),
            Map.entry("runtime_id", "bal-runtime"), Map.entry("layer_id", "bal-layer"), Map.entry("database_id", "bal-database"),
            Map.entry("table_id", "bal-table"), Map.entry("infrastructure_id", "bal-infrastructure"),
            Map.entry("identity_id", FullContext.IDENTITY_A), Map.entry("owner", "c7-user-a"), Map.entry("user_id", "c7-user-a"),
            Map.entry("role_id", "0000-0000-0000-0007"), Map.entry("principal_type", "user"), Map.entry("principal_id", "c7-user-a"),
            Map.entry("resource_type", "project"), Map.entry("resource_id", "c7-project-a"), Map.entry("scope", "user"));

    /** Values that the application reads back and VALIDATES (enums, currencies, JSON subtypes): else an artificial 500. */
    static final Map<String, String> VALID = Map.ofEntries(
            Map.entry("s_support.ticket.status", "OPEN"),
            Map.entry("s_billing.payment_method.details", "{\"type\":\"credit_card\"}"),
            Map.entry("s_iam.identity_provider.type", "oidc"),
            // a tenant infrastructure is only read and written as `private`
            Map.entry("s_system.infrastructure.type", "private"),
            // REALISTIC fixtures (2026-10-03): without them, the mapper threw (invalid JSON, missing
            // polymorphic type, dummy certificate) and the WritesAreRealTest and
            // WritesRequireAPermissionTest guards stayed silent on five families (artificial 500).
            Map.entry("s_system.bucket.uri", "{\"type\":\"generic\"}"),
            Map.entry("s_system.endpoint.uri", "{\"type\":\"generic\"}"),
            // `external`: nothing to provision (neither Kubernetes nor Trino) in the harness
            Map.entry("s_system.datawarehouse.type", "external"),
            Map.entry("s_system.datawarehouse.options", "{\"type\":\"postgresql\"}"),
            Map.entry("s_system.stream.type", "external"),
            Map.entry("s_system.stream.options", "{\"type\":\"kafka\"}"),
            // a connection read back and revalidated by a PATCH: a complete database, secret included
            Map.entry("s_system.data_connection.type", "postgresql"),
            Map.entry("s_system.data_connection.host", "db.example.com"),
            Map.entry("s_system.data_connection.database_name", "ventes"),
            Map.entry("s_system.data_connection.username", "reader"),
            Map.entry("s_system.data_connection.secret_id", "bal-secret"),
            // a realm read back and revalidated by a PATCH: a valid KDC; a keytab identity of this realm
            Map.entry("s_system.kerberos_realm.kdcs", "kdc.sweep.test"),
            Map.entry("s_system.kerberos_identity.realm_id", "bal-realm"),
            Map.entry("s_system.kerberos_identity.source", "keytab"),
            Map.entry("s_system.enrollment.device_certificate", EnrollmentMaterial.DEVICE_CERTIFICATE),
            Map.entry("s_system.enrollment.platform_public_key", EnrollmentMaterial.PLATFORM_PUBLIC_KEY),
            // SENSITIVE columns filled in (2026-10-04): a PATCH that erases them must be visible
            // (WritesAreRealTest, comparison of the row before and after).
            // a firewall rule targets a CIDR, not JSON
            Map.entry("s_firewall.firewall_rule.target", "10.0.0.0/8"),
            // ... and a VALID rule (2026-10-06, FirewallRuleValidation): a PATCH revalidates the whole rule
            Map.entry("s_firewall.firewall_rule.type", "egress"),
            Map.entry("s_firewall.firewall_rule.source", "internal"),
            Map.entry("s_firewall.firewall_rule.ports", "443"),
            Map.entry("s_firewall.firewall_rule.protocol", "tcp"),
            Map.entry("s_iam.identity_provider.client_secret", "sweep-secret"),
            Map.entry("s_iam.identity.secret", "sweep-secret"),
            Map.entry("s_iam.user.password", "sweep-password"),
            Map.entry("s_system.datawarehouse.password", "sweep-password"),
            Map.entry("s_system.stream.password", "sweep-password"),
            Map.entry("s_system.run_trigger.type", "webhook"),
            Map.entry("s_system.run_trigger.target_kind", "job"),
            Map.entry("s_system.run_trigger.target_id", "bal-job"),
            Map.entry("s_system.backfill.kind", "job"),
            Map.entry("s_system.backfill.target_id", "bal-job"),
            Map.entry("s_system.backfill.status", "running"),
            Map.entry("currency", "EUR"),
            Map.entry("product_type", "INSTANCE"));

    /**
     * A real test enrollment certificate, in the format read back by {@code R2dbcEnrollmentRepositoryAdapterImpl}:
     * a PKCS#12 (SUN provider, empty password) that carries the certificate under the alias {@code device},
     * and the platform's public key in X.509, both in base64. EC prime256v1 keys, as in production.
     */
    static final class EnrollmentMaterial {
        static final String DEVICE_CERTIFICATE;
        static final String PLATFORM_PUBLIC_KEY;

        static {
            try {
                java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
                generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
                java.security.KeyPair device = generator.generateKeyPair();
                java.security.KeyPair platform = generator.generateKeyPair();
                java.util.Date now = new java.util.Date();
                org.bouncycastle.asn1.x500.X500Name name = new org.bouncycastle.asn1.x500.X500Name("CN=sweep");
                org.bouncycastle.cert.X509CertificateHolder holder = new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(
                        name, java.math.BigInteger.ONE, now, new java.util.Date(now.getTime() + 86_400_000L), name, device.getPublic())
                        .build(new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder("SHA256withECDSA").build(device.getPrivate()));
                java.security.cert.X509Certificate certificate = new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().getCertificate(holder);
                java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12", "SUN");
                store.load(null, null);
                store.setCertificateEntry("device", certificate);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                store.store(out, "".toCharArray());
                DEVICE_CERTIFICATE = java.util.Base64.getEncoder().encodeToString(out.toByteArray());
                PLATFORM_PUBLIC_KEY = java.util.Base64.getEncoder().encodeToString(platform.getPublic().getEncoded());
            } catch (Exception e) {
                throw new IllegalStateException("test enrollment material", e);
            }
        }
    }

    /** Text columns that carry JSON (read by the application): an empty object or list. */
    static final Set<String> JSON_OBJECT = Set.of("metadata", "labels", "target", "settings", "configuration", "notifications",
            "definition", "details", "schema", "spec", "vars", "options", "company", "contact");
    static final Set<String> JSON_ARRAY = Set.of("libraries", "secrets", "parameters", "tasks", "requests", "items", "tags");

    private static boolean seeded;

    /** Rewrites the rows that a test deleted ({@code on conflict do nothing} keeps the others). */
    public static synchronized List<String> reseed() throws Exception {
        seeded = false;
        return seed();
    }

    /** Writes one row per type, once per JVM; {@code on conflict do nothing}. Returns the insert errors. */
    static synchronized List<String> seed() throws Exception {
        List<String> errors = new ArrayList<>();
        if (seeded) {
            return errors;
        }
        seeded = true;
        Map<String, Target> distinct = new LinkedHashMap<>();
        TARGETS.values().forEach(t -> distinct.putIfAbsent(t.table() + "/" + t.id(), t));
        try (Connection c = FullContext.connection()) {
            for (Target t : distinct.values()) {
                String sql = insert(c, t);
                try (PreparedStatement statement = c.prepareStatement(sql)) {
                    statement.execute();
                } catch (Exception e) {
                    errors.add(t.table() + ": " + e.getMessage());
                }
            }
        }
        return errors;
    }

    /**
     * Removes the sweep's rows, in the reverse order of their writing (children first). Without
     * this, they stay in the database shared by the whole test JVM: the dummy public key of
     * {@code bal-device} made every job deletion of the tenant fail with a 500
     * ({@code OrphanAssignmentsContextTest}, which reads devices). Returns the errors.
     */
    static synchronized List<String> purge() throws Exception {
        List<String> errors = new ArrayList<>();
        Map<String, Target> distinct = new LinkedHashMap<>();
        TARGETS.values().forEach(t -> distinct.putIfAbsent(t.table() + "/" + t.id(), t));
        List<Target> reversed = new ArrayList<>(distinct.values());
        java.util.Collections.reverse(reversed);
        try (Connection c = FullContext.connection()) {
            for (Target t : reversed) {
                try (PreparedStatement statement = c.prepareStatement("delete from " + t.table() + " where id = ?")) {
                    statement.setString(1, t.id());
                    statement.execute();
                } catch (Exception e) {
                    errors.add(t.table() + ": " + e.getMessage());
                }
            }
        }
        seeded = false;
        return errors;
    }

    /** Suffix of the copy of a row WITHOUT a tenant ({@code tenant_id} NULL), where the column allows it. */
    static final String GLOBAL = "-global";

    /**
     * Writes, for each type whose {@code tenant_id} allows NULL, a copy without a tenant
     * ({@code <id>-global}): the case of debt 29 (a read that sees it, a write that does not
     * touch it). Returns the targets written.
     */
    static synchronized List<Target> seedGlobals() throws Exception {
        List<Target> written = new ArrayList<>();
        Map<String, Target> distinct = new LinkedHashMap<>();
        TARGETS.values().forEach(t -> distinct.putIfAbsent(t.table() + "/" + t.id(), t));
        try (Connection c = FullContext.connection()) {
            for (Target t : distinct.values()) {
                Target global = new Target(t.table(), t.id() + GLOBAL);
                String sql = insert(c, global, true);
                if (sql == null) {
                    continue;
                }
                try (PreparedStatement statement = c.prepareStatement(sql)) {
                    statement.execute();
                    written.add(global);
                } catch (Exception e) {
                    // an impossible copy (constraint) is not a finding: it is not measured
                }
            }
        }
        return written;
    }

    static synchronized void purgeGlobals() throws Exception {
        Map<String, Target> distinct = new LinkedHashMap<>();
        TARGETS.values().forEach(t -> distinct.putIfAbsent(t.table() + "/" + t.id(), t));
        try (Connection c = FullContext.connection()) {
            for (Target t : distinct.values()) {
                try (PreparedStatement statement = c.prepareStatement("delete from " + t.table() + " where id = ?")) {
                    statement.setString(1, t.id() + GLOBAL);
                    statement.execute();
                } catch (Exception ignored) {
                    // table without an id column, or missing row
                }
            }
        }
    }

    private static String insert(Connection c, Target t) throws Exception {
        return insert(c, t, false);
    }

    /** {@code global}: {@code tenant_id} left NULL; {@code null} if the column does not allow it. */
    private static String insert(Connection c, Target t, boolean global) throws Exception {
        String[] parts = t.table().replace("\"", "").split("\\.");
        List<String> cols = new ArrayList<>();
        List<String> vals = new ArrayList<>();
        boolean tenantScoped = false;
        try (PreparedStatement q = c.prepareStatement("""
                select column_name, data_type, is_nullable, column_default, coalesce(character_maximum_length, 0)
                from information_schema.columns where table_schema = ? and table_name = ? order by ordinal_position""")) {
            q.setString(1, parts[0]);
            q.setString(2, parts[1]);
            try (ResultSet rs = q.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString(1);
                    String type = rs.getString(2);
                    boolean required = "NO".equals(rs.getString(3)) && rs.getString(4) == null;
                    int max = rs.getInt(5);
                    String value;
                    if (global && "tenant_id".equals(col)) {
                        tenantScoped = true;
                        if (required || "NO".equals(rs.getString(3))) {
                            return null;
                        }
                        continue;
                    }
                    if ("id".equals(col)) {
                        value = quote(t.id());
                    } else if ("name".equals(col)) {
                        value = quote(t.id());
                    } else if (VALID.containsKey(parts[0] + "." + parts[1] + "." + col)) {
                        value = quote(VALID.get(parts[0] + "." + parts[1] + "." + col));
                    } else if (VALID.containsKey(col)) {
                        value = quote(VALID.get(col));
                    } else if (LINKS.containsKey(col)) {
                        value = quote(LINKS.get(col));
                    } else if (!required) {
                        continue;
                    } else if (type.contains("timestamp")) {
                        value = "now()";
                    } else if (type.equals("boolean")) {
                        value = "false";
                    } else if (type.equals("integer") || type.equals("bigint") || type.equals("numeric") || type.equals("smallint")) {
                        value = "0";
                    } else if (type.equals("jsonb") || type.equals("json")) {
                        value = JSON_ARRAY.contains(col) ? "'[]'" : "'{}'";
                    } else if (type.equals("bytea")) {
                        value = "'\\x00'::bytea";
                    } else if (JSON_ARRAY.contains(col)) {
                        value = "'[]'";
                    } else if (JSON_OBJECT.contains(col)) {
                        value = "'{}'";
                    } else {
                        String text = "sweep";
                        value = quote(max > 0 && text.length() > max ? text.substring(0, max) : text);
                    }
                    cols.add("\"" + col + "\"");
                    vals.add(value);
                }
            }
        }
        if (global && !tenantScoped) {
            return null;
        }
        return "insert into " + t.table() + " (" + String.join(", ", cols) + ") values (" + String.join(", ", vals) + ") on conflict do nothing";
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    private RealResources() {
    }
}
