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
 * Une ressource RÉELLE de chaque type dans le locataire A, propriété d'alice, pour le balayage des
 * écritures : un 404 sur un identifiant inventé ne prouve rien — l'écriture pourrait n'avoir aucun
 * contrôle de droit et échouer seulement parce que la ressource n'existe pas (c'est ainsi que les
 * graphes, sans aucun contrôle, passaient). Lignes écrites en SQL, colonnes obligatoires remplies
 * d'après le schéma ({@code information_schema}) : la table change, le jeu suit.
 */
final class RealResources {

    static final String TENANT_A = FullContext.TENANT_A;

    /** paramètre de chemin → (table, identifiant). Plusieurs noms pour le même type (camel et snake). */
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
        // un usage (facturation) rattaché au projet : sans lui, la lecture de /usages ne se mesure que si un autre
        // test de la même JVM en a laissé (le paramètre n'existe pas au contrat : seul l'insert compte)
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
        // 2026-10-19 : un terme du glossaire du locataire A
        put("s_meta.glossary_term", "bal-term", "term_id");
        // Orchestration (2026-10-10) : un déclencheur (webhook, cible bal-job) et un backfill de bal-job.
        put("s_system.run_trigger", "bal-trigger", "triggerId", "trigger_id");
        put("s_system.backfill", "bal-backfill", "backfillId", "backfill_id");
        // lot L07 (2026-10-10) : une connexion de données du projet A
        put("s_system.data_connection", "bal-connection", "connectionId");
        // ADR 0114, lot K2 (2026-11-25) : un realm Kerberos déclaré du locataire A, et une identité du projet A qui le
        // désigne (son paramètre n'est pas celui du contrat, {identityId} étant pris par l'IAM : seul l'insert compte —
        // il rend le realm « en usage » et la liste des identités non vide).
        put("s_system.kerberos_realm", "bal-realm", "realmId");
        put("s_system.kerberos_identity", "bal-kidentity", "kerberosIdentityId");
    }

    private static void put(String table, String id, String... params) {
        for (String p : params) {
            TARGETS.put(p, new Target(table, id));
        }
    }

    /** Valeurs imposées par nom de colonne : les rattachements, et les noms que la route lit (couches…). */
    static final Map<String, String> LINKS = Map.ofEntries(
            Map.entry("tenant_id", TENANT_A), Map.entry("project_id", "c7-projet-a"), Map.entry("job_id", "bal-job"),
            Map.entry("workflow_id", "bal-workflow"), Map.entry("experiment_id", "bal-experiment"),
            Map.entry("runtime_id", "bal-runtime"), Map.entry("layer_id", "bal-layer"), Map.entry("database_id", "bal-database"),
            Map.entry("table_id", "bal-table"), Map.entry("infrastructure_id", "bal-infrastructure"),
            Map.entry("identity_id", FullContext.IDENTITY_A), Map.entry("owner", "c7-user-a"), Map.entry("user_id", "c7-user-a"),
            Map.entry("role_id", "0000-0000-0000-0007"), Map.entry("principal_type", "user"), Map.entry("principal_id", "c7-user-a"),
            Map.entry("resource_type", "project"), Map.entry("resource_id", "c7-projet-a"), Map.entry("scope", "user"));

    /** Valeurs que l'application relit et VALIDE (énumérations, devises, sous-types JSON) : sinon un 500 d'artefact. */
    static final Map<String, String> VALID = Map.ofEntries(
            Map.entry("s_support.ticket.status", "OPEN"),
            Map.entry("s_billing.payment_method.details", "{\"type\":\"credit_card\"}"),
            Map.entry("s_iam.identity_provider.type", "oidc"),
            // une infrastructure de locataire n'est lue et écrite que `private`
            Map.entry("s_system.infrastructure.type", "private"),
            // Fixtures RÉALISTES (2026-10-03) : sans elles, le mappeur levait (JSON invalide, type
            // polymorphe absent, certificat factice) et les gardes WritesAreRealTest et
            // WritesRequireAPermissionTest se taisaient sur cinq familles (500 d'artefact).
            Map.entry("s_system.bucket.uri", "{\"type\":\"generic\"}"),
            Map.entry("s_system.endpoint.uri", "{\"type\":\"generic\"}"),
            // `external` : rien à provisionner (ni Kubernetes, ni Trino) dans le harnais
            Map.entry("s_system.datawarehouse.type", "external"),
            Map.entry("s_system.datawarehouse.options", "{\"type\":\"postgresql\"}"),
            Map.entry("s_system.stream.type", "external"),
            Map.entry("s_system.stream.options", "{\"type\":\"kafka\"}"),
            // une connexion relue et revalidée par un PATCH : une base complète, secret compris
            Map.entry("s_system.data_connection.type", "postgresql"),
            Map.entry("s_system.data_connection.host", "db.example.com"),
            Map.entry("s_system.data_connection.database_name", "ventes"),
            Map.entry("s_system.data_connection.username", "lecteur"),
            Map.entry("s_system.data_connection.secret_id", "bal-secret"),
            // un realm relu et revalidé par un PATCH : un KDC valide ; une identité keytab de ce realm
            Map.entry("s_system.kerberos_realm.kdcs", "kdc.balayage.test"),
            Map.entry("s_system.kerberos_identity.realm_id", "bal-realm"),
            Map.entry("s_system.kerberos_identity.source", "keytab"),
            Map.entry("s_system.enrollment.device_certificate", EnrollmentMaterial.DEVICE_CERTIFICATE),
            Map.entry("s_system.enrollment.platform_public_key", EnrollmentMaterial.PLATFORM_PUBLIC_KEY),
            // Colonnes SENSIBLES remplies (2026-10-04) : un PATCH qui les efface doit se voir
            // (WritesAreRealTest, comparaison de la ligne avant et après).
            // une règle de pare-feu vise un CIDR, pas du JSON
            Map.entry("s_firewall.firewall_rule.target", "10.0.0.0/8"),
            // ... et une règle VALIDE (2026-10-06, FirewallRuleValidation) : un PATCH revalide la règle entière
            Map.entry("s_firewall.firewall_rule.type", "egress"),
            Map.entry("s_firewall.firewall_rule.source", "internal"),
            Map.entry("s_firewall.firewall_rule.ports", "443"),
            Map.entry("s_firewall.firewall_rule.protocol", "tcp"),
            Map.entry("s_iam.identity_provider.client_secret", "secret-de-balayage"),
            Map.entry("s_iam.identity.secret", "secret-de-balayage"),
            Map.entry("s_iam.user.password", "mot-de-passe-de-balayage"),
            Map.entry("s_system.datawarehouse.password", "mot-de-passe-de-balayage"),
            Map.entry("s_system.stream.password", "mot-de-passe-de-balayage"),
            Map.entry("s_system.run_trigger.type", "webhook"),
            Map.entry("s_system.run_trigger.target_kind", "job"),
            Map.entry("s_system.run_trigger.target_id", "bal-job"),
            Map.entry("s_system.backfill.kind", "job"),
            Map.entry("s_system.backfill.target_id", "bal-job"),
            Map.entry("s_system.backfill.status", "running"),
            Map.entry("currency", "EUR"),
            Map.entry("product_type", "INSTANCE"));

    /**
     * Un vrai certificat d'enrôlement de test, au format que relit {@code R2dbcEnrollmentRepositoryAdapterImpl} :
     * un PKCS#12 (fournisseur SUN, mot de passe vide) qui porte le certificat sous l'alias {@code device},
     * et la clé publique de la plateforme en X.509, les deux en base64. Clés EC prime256v1, comme en production.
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
                org.bouncycastle.asn1.x500.X500Name name = new org.bouncycastle.asn1.x500.X500Name("CN=balayage");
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
                throw new IllegalStateException("matériel d'enrôlement de test", e);
            }
        }
    }

    /** Colonnes texte qui portent du JSON (lu par l'application) : un objet ou une liste vides. */
    static final Set<String> JSON_OBJECT = Set.of("metadata", "labels", "target", "settings", "configuration", "notifications",
            "definition", "details", "schema", "spec", "vars", "options", "company", "contact");
    static final Set<String> JSON_ARRAY = Set.of("libraries", "secrets", "parameters", "tasks", "requests", "items", "tags");

    private static boolean seeded;

    /** Réécrit les lignes qu'un test a supprimées ({@code on conflict do nothing} garde les autres). */
    static synchronized List<String> reseed() throws Exception {
        seeded = false;
        return seed();
    }

    /** Écrit une ligne par type, une fois par JVM ; {@code on conflict do nothing}. Rend les erreurs d'insertion. */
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
                    errors.add(t.table() + " : " + e.getMessage());
                }
            }
        }
        return errors;
    }

    /**
     * Retire les lignes du balayage, dans l'ordre inverse de leur écriture (les enfants d'abord). Sans
     * cela, elles restent dans la base partagée par toute la JVM de test : la clé publique factice de
     * {@code bal-device} faisait tomber en 500 toute suppression de job du locataire
     * ({@code OrphanAssignmentsContextTest}, qui lit les devices). Rend les erreurs.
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
                    errors.add(t.table() + " : " + e.getMessage());
                }
            }
        }
        seeded = false;
        return errors;
    }

    /** Suffixe de la copie SANS locataire d'une ligne ({@code tenant_id} NULL), là où la colonne l'admet. */
    static final String GLOBAL = "-global";

    /**
     * Écrit, pour chaque type dont {@code tenant_id} admet NULL, une copie sans locataire
     * ({@code <id>-global}) : le cas de la dette 29 (une lecture qui la voit, une écriture qui ne la
     * touche pas). Rend les cibles écrites.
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
                    // une copie impossible (contrainte) n'est pas un constat : elle n'est pas mesurée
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
                    // table sans colonne id ou ligne absente
                }
            }
        }
    }

    private static String insert(Connection c, Target t) throws Exception {
        return insert(c, t, false);
    }

    /** {@code global} : {@code tenant_id} laissé NULL ; {@code null} si la colonne ne l'admet pas. */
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
                        String text = "balayage";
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
