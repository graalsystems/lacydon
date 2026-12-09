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
 * « Un 2xx sur une création est une ligne en base » (2026-10-05) — le pendant de {@link WritesAreRealTest} pour
 * les {@code POST}. Chaque opération du contrat qui déclare 201 est appelée par un Tenant Administrator avec le
 * corps plausible du balayage ; si elle répond 2xx avec un {@code id}, cet id doit exister dans une table de la
 * base (recherché dans toutes celles qui ont une colonne {@code id}). Un refus ou une validation n'est pas un
 * constat. Les écarts voulus sont dans {@code rbac/creations-sans-ligne.tsv}, liste qui ne peut que baisser.
 */
class CreationsAreRealTest extends FullContextTest {

    static final String INVENTORY = "rbac/creations-sans-ligne.tsv";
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
                return; // un dépôt de fichier : le harnais n'a pas de stockage objet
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

    /** La table qui porte la ligne {@code id}, ou {@code null}. */
    private static String tableOf(List<String> tables, String id) {
        for (String table : tables) {
            if ("1".equals(FullContext.queryString("select count(*)::text from " + table + " where id = '" + id.replace("'", "''") + "'"))) {
                return table;
            }
        }
        return null;
    }

    /**
     * Ce que la mesure a créé ne survit pas : la base est partagée par toute la JVM de test. Mesuré le
     * 2026-10-05 : sans ce ménage, l'affectation créée par {@code POST /assignments} donnait un rôle à carole
     * (l'utilisatrice SANS affectation des autres gardes), et quinze tests tombaient.
     */
    private static void forget(String table, String id) {
        String quoted = id.replace("'", "''");
        FullContext.sql("delete from s_iam.role_assignment where resource_id = '" + quoted + "' or principal_id = '" + quoted + "'",
                "delete from " + table + " where id = '" + quoted + "'");
    }

    @Test
    @DisplayName("une création qui répond 2xx avec un id a écrit une ligne portant cet id")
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
                    verdict = table != null ? "ligne " + id.group(1) + " (" + table + ")" : "AUCUNE LIGNE pour " + id.group(1);
                    if (table != null) {
                        forget(table, id.group(1));
                    }
                    if (verdict.startsWith("AUCUNE")) {
                        observed.put("POST " + c.path(), status + " sans ligne");
                    }
                } else {
                    verdict = "2xx sans id";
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
                gone.add(k + " (attendu « " + v + " »)");
            }
        });
        System.out.println("CreationsAreRealTest : " + measured + " créations mesurées sur " + report.size());
        assertThat(measured).as("créations mesurées (un garde qui ne mesure rien serait vert)").isGreaterThan(5);
        assertThat(news).as("créations 2xx sans ligne, absentes de " + INVENTORY).isEmpty();
        assertThat(gone).as("lignes de " + INVENTORY + " qui ne se constatent plus : les retirer").isEmpty();
    }
}
