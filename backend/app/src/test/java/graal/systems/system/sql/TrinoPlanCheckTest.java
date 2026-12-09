package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * L'isolation entre locataires du Trino de la plateforme, éprouvée sur des plans RÉELS.
 *
 * <p>Les fixtures de {@code sql/trino-483/} ont été capturées le 2026-10-02 sur le Trino 483 de la
 * pile k3d (catalogue {@code iceberg}), session {@code graal-query} — l'utilisateur sous lequel
 * l'adaptateur analyse et exécute — et schéma par défaut {@code t_energie_demo}. Deux exceptions,
 * capturées sous {@code graal-api} parce que le moteur refuse déjà {@code graal-query} :
 * {@code e2-system-runtime-nodes} (« Cannot access catalog system ») et {@code h2-ctas} (« Cannot
 * create table »). Le schéma {@code t_autre_demo}, sa table {@code secret_voisin} et les vues
 * {@code zz_revue_vue_*} ont été créés pour la capture, puis supprimés.</p>
 *
 * <ul>
 *   <li>une VUE apparaît dans le plan par ses tables SOUS-JACENTES, pas sous son nom
 *       ({@code c1}, {@code c2}) ;</li>
 *   <li>une table de métadonnées Iceberg apparaît sous son nom {@code t$snapshots} dans le schéma
 *       de sa table ({@code d1} à {@code d4}, {@code h1}) : celles du locataire sont acceptées, celles
 *       d'un autre schéma refusées ;</li>
 *   <li>une table éliminée par le planificateur ({@code WHERE false}, {@code LIMIT 0}) DISPARAÎT du
 *       plan ({@code i1}, {@code i2}) : seule la description de la sortie la montre encore.</li>
 * </ul>
 */
class TrinoPlanCheckTest {

    private static final String CATALOG = "iceberg";
    private static final String SCHEMA = "t_energie_demo";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String explain(String name) {
        return resource("/sql/trino-483/explain-io/" + name + ".json");
    }

    private static String resource(String path) {
        try (InputStream in = TrinoPlanCheckTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertForbidden(String plan, String description) {
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkPlan(plan, CATALOG, SCHEMA))
                .as(description)
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
    }

    @ParameterizedTest(name = "accepté : {0}")
    @ValueSource(strings = {
            "a-lecture-simple",          // SELECT … FROM temperature_quotidienne
            "c2-vue-interne",            // vue du schéma sur une table du schéma : la table sous-jacente
            "d1-snapshots",              // "preuve_facade$snapshots" : métadonnées d'une table du locataire
            "d2-files",
            "d3-history",
            "h1-properties",
            "f1-select-1",               // aucune table
            "f2-values"
    })
    void realPlansInsideTheTenantSchemaAreAccepted(String name) {
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain(name), CATALOG, SCHEMA)).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "refusé : {0}")
    @ValueSource(strings = {
            "b-jointure-autre-schema",   // jointure avec iceberg.t_autre_demo.secret_voisin
            "c1-vue-externe",            // vue du schéma qui lit t_autre_demo : le plan montre t_autre_demo
            "d4-snapshots-autre-schema", // "secret_voisin$snapshots" d'un autre schéma
            "e1-information-schema",     // iceberg.information_schema.tables
            "e2-system-runtime-nodes",   // catalogue system
            "h2-ctas",                   // écriture : outputTable
            "i3-count-autre-schema",
            "i5-sous-requete-scalaire"
    })
    void realPlansOutsideTheTenantSchemaAreRefused(String name) {
        assertForbidden(explain(name), name);
    }

    @Test
    @DisplayName("FAIL-CLOSED : plan sans inputTableColumnInfos, ou d'un format inattendu ⇒ refus")
    void malformedPlansAreRefused() {
        ObjectNode real = (ObjectNode) JSON.readTree(explain("b-jointure-autre-schema"));

        ObjectNode missing = real.deepCopy();
        missing.remove("inputTableColumnInfos");
        assertForbidden(missing.toString(), "champ absent (plan réel de la jointure, champ retiré)");

        ObjectNode nul = real.deepCopy();
        nul.putNull("inputTableColumnInfos");
        assertForbidden(nul.toString(), "champ null");

        ObjectNode object = real.deepCopy();
        object.set("inputTableColumnInfos", real.get("inputTableColumnInfos").get(0));
        assertForbidden(object.toString(), "un objet au lieu d'un tableau");

        ObjectNode text = real.deepCopy();
        text.put("inputTableColumnInfos", "iceberg.t_autre_demo.secret_voisin");
        assertForbidden(text.toString(), "une chaîne au lieu d'un tableau");

        ObjectNode unknown = (ObjectNode) JSON.readTree(explain("a-lecture-simple"));
        unknown.putArray("inputTableFunctionInfos");
        assertForbidden(unknown.toString(), "champ inconnu à la racine (format d'une autre version)");

        for (String plan : List.of("", "   ", "pas du json", "{", "[]", "null", "42", "\"plan\"")) {
            assertForbidden(plan, "plan illisible : " + plan);
        }
        assertForbidden(null, "plan null");
    }

    @Test
    @DisplayName("FAIL-CLOSED : une entrée sans catalogue, schéma ou table, ou de type inattendu ⇒ refus")
    void malformedEntriesAreRefused() {
        String inside = "{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}";
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan("{\"inputTableColumnInfos\":[{\"table\":" + inside + "}]}", CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        for (String entry : List.of(
                "{}",
                "null",
                "42",
                "[]",
                "{\"table\":null}",
                "{\"table\":\"iceberg.t_energie_demo.t\"}",
                "{\"table\":{\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":null}}",
                "{\"table\":{\"catalog\":[\"iceberg\"],\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":[\"t_energie_demo\"],\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":{}}}}",
                "{\"table\":{\"catalog\":\"ICEBERG\",\"schemaTable\":{\"schema\":\"t_energie_demo\",\"table\":\"t\"}}}",
                "{\"table\":{\"catalog\":\"iceberg\",\"schemaTable\":{\"schema\":\"T_ENERGIE_DEMO\",\"table\":\"t\"}}}")) {
            assertForbidden("{\"inputTableColumnInfos\":[{\"table\":" + inside + "}," + entry + "]}", entry);
        }
    }

    @Test
    @DisplayName("une écriture est refusée, quelle que soit la forme de outputTable ; outputTable null est une lecture")
    void writesAreRefused() {
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":{}}", "outputTable vide");
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":\"x\"}", "outputTable chaîne");
        assertForbidden("{\"inputTableColumnInfos\":[],\"outputTable\":false}", "outputTable booléen");
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan("{\"inputTableColumnInfos\":[],\"outputTable\":null}", CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }

    // ── Les tables éliminées par le planificateur ──────────────────────────────────────────────

    private static List<JdbcDataWarehouseSqlAdapter.ColumnOrigin> describeOutput(String name) {
        JsonNode columns = JSON.readTree(resource("/sql/trino-483/describe-output/" + name + ".json")).get("columns");
        List<JdbcDataWarehouseSqlAdapter.ColumnOrigin> origins = new ArrayList<>();
        for (JsonNode c : columns) {
            origins.add(new JdbcDataWarehouseSqlAdapter.ColumnOrigin(
                    c.get("catalog").stringValue(), c.get("schema").stringValue(), c.get("table").stringValue()));
        }
        return origins;
    }

    @Test
    @DisplayName("WHERE false / LIMIT 0 sur un autre schéma : absent du plan IO, refusé par la description de la sortie")
    void prunedTablesAreCaughtByTheOutputDescription() {
        // Le plan IO réel d'une lecture élaguée d'un autre schéma est VIDE : le contrôle du plan seul
        // la laissait passer, et la réponse portait les noms et types des colonnes du voisin.
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain("i1-where-false-autre-schema"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkPlan(explain("i2-limit-0-autre-schema"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();

        for (String name : List.of("i1-where-false-autre-schema", "j1-left-join-branche-elaguee")) {
            assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput(name), CATALOG, SCHEMA))
                    .as(name)
                    .isInstanceOf(InternalException.class)
                    .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DATAWAREHOUSE_QUERY_FORBIDDEN"));
        }
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput("a-lecture-simple"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
        // Une expression dérivée n'a pas d'origine : acceptée (limite connue, voir checkOutputOrigins).
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(describeOutput("j2-expression-derivee"), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("FAIL-CLOSED : une origine de colonne partielle est refusée")
    void partialOriginsAreRefused() {
        for (JdbcDataWarehouseSqlAdapter.ColumnOrigin o : List.of(
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "", "t"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("", "t_energie_demo", "t"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "t_energie_demo", ""),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("iceberg", "t_autre_demo", "x"),
                new JdbcDataWarehouseSqlAdapter.ColumnOrigin("system", "runtime", "nodes"))) {
            assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(List.of(o), CATALOG, SCHEMA))
                    .as(o.toString())
                    .isInstanceOf(InternalException.class);
        }
        assertThatCode(() -> JdbcDataWarehouseSqlAdapter.checkOutputOrigins(
                List.of(new JdbcDataWarehouseSqlAdapter.ColumnOrigin(null, null, null),
                        new JdbcDataWarehouseSqlAdapter.ColumnOrigin("", "", "")), CATALOG, SCHEMA))
                .doesNotThrowAnyException();
    }
}
