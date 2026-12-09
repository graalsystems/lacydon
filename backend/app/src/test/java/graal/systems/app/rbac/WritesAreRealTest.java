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
 * Dette 29, la famille entière (2026-10-03) : « un code de succès est une écriture constatée en base ».
 * Chaque {@code PATCH} et chaque {@code DELETE} du contrat qui désigne une ressource
 * ({@code …/{id}} en fin de chemin) est appelé par un Tenant Administrator sur une VRAIE ligne
 * ({@link RealResources}) ; s'il répond 2xx, la base doit le montrer : le marqueur du {@code PATCH}
 * écrit dans la ligne (là où la table a une colonne {@code description}), la ligne disparue après le
 * {@code DELETE}. Et chaque ressource dont {@code tenant_id} admet NULL est rejouée sur une copie SANS
 * locataire : un Tenant Administrator ne doit JAMAIS y obtenir un 2xx — une ligne sans locataire
 * appartient à la plateforme (infrastructure globale, rôle du catalogue…). Mesuré le 2026-10-03 : il
 * modifiait et supprimait l'infrastructure globale (200 et 202, écrits). Un refus (403, 404, 501…)
 * n'est pas un constat : seuls un succès menteur, ou un succès sur une ligne de la plateforme, le sont. Les écarts voulus sont dans {@code rbac/ecritures-sans-effet.tsv}, liste qui ne peut que baisser.
 */
class WritesAreRealTest extends FullContextTest {

    static final String INVENTORY = "rbac/ecritures-sans-effet.tsv";

    @BeforeEach
    void seed() throws Exception {
        FullContext.seedTwoTenants();
        RealResources.reseed();
    }

    @AfterAll
    static void purge() throws Exception {
        RealResources.purgeGlobals();
        assertThat(RealResources.purge()).as("lignes du constat non retirées").isEmpty();
    }

    record Case(WritesRequireAPermissionTest.Operation op, String table, String id, String variant) {
        String key() {
            return this.op.key() + "\t" + this.variant;
        }
    }

    /** Les opérations qui désignent une ressource connue de {@link RealResources} par leur DERNIER paramètre. */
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
            cases.add(new Case(op, target.table(), target.id() + (global ? RealResources.GLOBAL : ""), global ? "sans-locataire" : "locataire"));
        }
        return cases;
    }

    private EntityExchangeResult<String> call(Case c, String body) {
        String uri = WritesRequireAPermissionTest.concrete(c.op().path());
        if (c.variant().equals("sans-locataire")) {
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

    /** Les colonnes que le PATCH a le droit de changer : celle qu'il nomme, et l'horodatage. */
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
     * Les colonnes dont une valeur PRÉSENTE avant le PATCH est perdue ou altérée après. Un ajout n'est pas
     * une perte : un champ nul rendu explicite, un défaut matérialisé ({@code number_brokers: 1}), {@code null}
     * devenu {@code {}}. Les colonnes texte qui portent du JSON sont comparées comme du JSON.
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

    /** Vrai si quelque chose de présent dans {@code before} manque ou diffère dans {@code after}. */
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
        // Une valeur en clair SCELLÉE à l'écriture (ADR 0015) n'est pas perdue : qu'elle s'ouvre sur la même
        // valeur est vérifié par un test dédié (IdentityProviderSecretContextTest).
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
    @DisplayName("un PATCH ou un DELETE qui répond 2xx a changé la base (dette 29, et la copie sans locataire)")
    void aSuccessIsAWriteSeenInTheDatabase() throws Exception {
        RealResources.seedGlobals();
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (boolean global : new boolean[]{false, true}) {
            for (Case c : cases("PATCH", global)) {
                // sans colonne `description`, l'écriture ne se constate pas ; la règle « jamais de 2xx
                // sur une ligne sans locataire », elle, vaut pour toutes les tables
                if ((!global && !hasColumn(c.table(), "description")) || "0".equals(count(c.table(), c.id(), null))) {
                    continue;
                }
                String marker = "constat-" + UUID.randomUUID();
                Map<String, Object> before = row(c.table(), c.id());
                EntityExchangeResult<String> r = call(c, "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"" + marker + "\"}]");
                int status = r.getStatus().value();
                boolean written = "1".equals(count(c.table(), c.id(), marker));
                // Un PATCH ne change QUE ce qu'il nomme (2026-10-04) : toute autre colonne modifiée — un
                // secret effacé parce qu'il ne survit pas à l'aller-retour JSON — est une perte de données.
                if (status / 100 == 2 && !global) {
                    Map<String, Object> after = row(c.table(), c.id());
                    List<String> touched = changedColumns(before, after);
                    if (!touched.isEmpty()) {
                        observed.put(c.key() + "\tcolonnes", "colonnes changées " + touched);
                        touched.forEach(col -> report.add("  " + col + " : " + before.get(col) + " → " + after.get(col)));
                    }
                }
                report.add(c.key() + "\t" + status + "\t" + (written ? "écrit" : "-"));
                if (status / 100 == 2 && global) {
                    observed.put(c.key(), status + " sur une ligne sans locataire");
                } else if (status / 100 == 2 && !written) {
                    observed.put(c.key(), status + " sans écriture");
                }
            }
        }
        // les suppressions en dernier : elles retirent les lignes des autres cas
        for (boolean global : new boolean[]{true, false}) {
            for (Case c : cases("DELETE", global)) {
                if ("0".equals(count(c.table(), c.id(), null))) {
                    continue;
                }
                EntityExchangeResult<String> r = call(c, null);
                int status = r.getStatus().value();
                boolean gone = "0".equals(count(c.table(), c.id(), null));
                report.add(c.key() + "\t" + status + "\t" + (gone ? "supprimé" : "-"));
                if (status / 100 == 2 && global) {
                    observed.put(c.key(), status + " sur une ligne sans locataire");
                } else if (status / 100 == 2 && !gone) {
                    observed.put(c.key(), status + " sans suppression");
                }
            }
        }
        Files.writeString(Path.of("target/ecritures-effet.tsv"), String.join("\n", report) + "\n");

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
                gone.add(k + " (attendu « " + v + " », observé « " + observed.getOrDefault(k, "écriture constatée ou refus") + " »)");
            }
        });
        assertThat(news).as("succès sans écriture, absents de " + INVENTORY).isEmpty();
        assertThat(gone).as("lignes de " + INVENTORY + " qui ne se constatent plus : les retirer (la liste ne fait que baisser)").isEmpty();
    }
}
