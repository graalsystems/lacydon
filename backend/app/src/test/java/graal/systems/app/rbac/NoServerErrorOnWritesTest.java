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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * « Un corps plausible n'obtient jamais une erreur serveur » (2026-10-05). Chaque écriture du contrat
 * (POST, PUT, PATCH, DELETE) est appelée par un Tenant Administrator — le principal qui va le plus loin —,
 * sur de vraies lignes ({@link RealResources}), avec le corps plausible du balayage. Une réponse 5xx est un
 * défaut : un champ manquant doit rendre un 400 qui le NOMME. Seuls 501 (fonction coupée), 503 et 504 (base
 * indisponible) sont contractuels. Les exceptions — des dépendances absentes du harnais, jamais un défaut du
 * code — sont dans {@code rbac/ecritures-5xx.tsv}, liste qui ne peut que baisser.
 */
class NoServerErrorOnWritesTest extends FullContextTest {

    static final String INVENTORY = "rbac/ecritures-5xx.tsv";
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

    private static List<String> tablesWithId() {
        String rows = FullContext.queryString("select string_agg(format('%I.%I', table_schema, table_name), ',') from information_schema.columns "
                + "where column_name = 'id' and table_schema like 's\\_%' and data_type in ('character varying', 'text')");
        return rows == null ? List.of() : List.of(rows.split(","));
    }

    /** Ce qu'une création a écrit ne survit pas (la base est partagée par toute la JVM de test). */
    private static void forget(List<String> tables, String id) {
        String quoted = id.replace("'", "''");
        if (quoted.startsWith("bal-") || quoted.startsWith("c7-")) {
            return; // une ligne de fixture, retirée par RealResources
        }
        FullContext.sql("delete from s_iam.role_assignment where resource_id = '" + quoted + "' or principal_id = '" + quoted + "'");
        for (String table : tables) {
            FullContext.sql("delete from " + table + " where id = '" + quoted + "'");
        }
    }

    @Test
    @DisplayName("aucune écriture d'un Tenant Administrator avec un corps plausible ne rend 5xx (hors 501, 503, 504)")
    void noServerError() throws Exception {
        String alice = FullContext.userToken(FullContext.REALM_A, "sub-a");
        List<String> tables = tablesWithId();
        List<WritesRequireAPermissionTest.Operation> ops = new ArrayList<>(WritesRequireAPermissionTest.writes());
        ops.sort((a, b) -> Boolean.compare("DELETE".equals(a.method()), "DELETE".equals(b.method()))); // suppressions en dernier
        Map<String, String> observed = new LinkedHashMap<>();
        List<String> report = new ArrayList<>();
        for (WritesRequireAPermissionTest.Operation op : ops) {
            if (op.hasBody() && op.contentType().startsWith("multipart/")) {
                continue; // dépôt de fichier : le harnais n'a pas de stockage objet
            }
            String uri = WritesRequireAPermissionTest.concrete(op.path());
            if ("DELETE".equals(op.method()) && uri.contains("/c7-")) {
                // supprimer un principal du harnais (alice, son identité…) polluerait les tests suivants
                report.add(op.key() + "\tnon mesuré (fixture du harnais)");
                continue;
            }
            var spec = this.client.method(HttpMethod.valueOf(op.method())).uri(uri)
                    .header("X-Tenant", FullContext.TENANT_A).header("Authorization", "Bearer " + alice)
                    .accept(MediaType.parseMediaType(op.accept().replace("*/*", "application/json")));
            String body = "PATCH".equals(op.method()) ? "[{\"op\":\"add\",\"path\":\"/description\",\"value\":\"plausible\"}]"
                    : WritesRequireAPermissionTest.PLAUSIBLE;
            EntityExchangeResult<String> r = (op.hasBody() ? spec.contentType(MediaType.parseMediaType(op.contentType())).bodyValue(body) : spec)
                    .exchange().expectBody(String.class).returnResult();
            int status = r.getStatus().value();
            String text = r.getResponseBody() == null ? "" : r.getResponseBody();
            report.add(op.key() + "\t" + status);
            if (status >= 500 && status != 501 && status != 503 && status != 504) {
                observed.put(op.key(), String.valueOf(status));
            }
            if (status / 100 == 2) {
                Matcher id = ID.matcher(text);
                if (id.find()) {
                    forget(tables, id.group(1));
                }
            }
        }
        Files.writeString(Path.of("target/ecritures-5xx.tsv"), String.join("\n", report) + "\n");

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
                gone.add(k + " (attendu " + v + ", observé " + observed.getOrDefault(k, "pas de 5xx") + ")");
            }
        });
        assertThat(report).as("écritures appelées (171 le 2026-10-05)").hasSizeGreaterThan(150);
        assertThat(news).as("erreurs serveur sur un corps plausible, absentes de " + INVENTORY).isEmpty();
        assertThat(gone).as("lignes de " + INVENTORY + " qui ne se constatent plus : les retirer").isEmpty();
    }
}
