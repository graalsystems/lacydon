package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** La ligne {@code GRAAL_RUN_RESULTS} d'un journal de run (dbt, dask) : la dernière valide l'emporte, le reste est ignoré. */
class RunResultsTest {

    @Test
    @DisplayName("la DERNIÈRE ligne marquée du journal est lue, en objet JSON")
    @SuppressWarnings("unchecked")
    void theLastMarkedLineWins() {
        String log = """
                Command: dbt run
                GRAAL_RUN_RESULTS {"type":"faux"}
                12:00:01  Completed successfully
                GRAAL_RUN_RESULTS {"type":"dbt","commands":[{"command":"run","exit_code":0,"counts":{"success":3}},{"command":"test","exit_code":0,"counts":{"pass":5}}]}
                Exit with status 0
                """;
        Map<String, Object> results = RunResults.parse(log).orElseThrow();
        assertThat(results).containsEntry("type", "dbt");
        List<Map<String, Object>> commands = (List<Map<String, Object>>) results.get("commands");
        assertThat(commands).extracting(c -> c.get("command")).containsExactly("run", "test");
        assertThat((Map<String, Object>) commands.get(1).get("counts")).containsEntry("pass", 5);
    }

    @Test
    @DisplayName("pas de ligne, JSON invalide, tableau ou ligne trop longue : rien")
    void invalidLinesAreIgnored() {
        assertThat(RunResults.parse(null)).isEmpty();
        assertThat(RunResults.parse("bonjour\nau revoir\n")).isEmpty();
        assertThat(RunResults.parse("GRAAL_RUN_RESULTS {pas du json")).isEmpty();
        assertThat(RunResults.parse("GRAAL_RUN_RESULTS [1,2,3]")).isEmpty();
        assertThat(RunResults.parse("GRAAL_RUN_RESULTS {\"x\":\"" + "a".repeat(RunResults.MAX_BYTES) + "\"}")).isEmpty();
    }

    @Test
    @DisplayName("sas : les sorties publiées (outputs : kind, name, bytes, uri) sont rangées intactes, après le listing recopié")
    @SuppressWarnings("unchecked")
    void sasOutputsAreKeptIntact() {
        String log = """
                NOTE: graal-sas 1.0 — SAS est une marque de SAS Institute Inc.
                                       Consommation par région
                NOTE: Publié : rapport.html → s3://energie-demo/rapports/Rapport-energie/run-1/rapport.html
                GRAAL_RUN_RESULTS {"engine":"graal-sas 1.0","exit_code":0,"errors":0,"warnings":1,"steps":4,"seconds":2.5,\
                "outputs":[{"kind":"HTML","name":"rapport.html","bytes":18342,"uri":"s3://energie-demo/rapports/Rapport-energie/run-1/rapport.html"},\
                {"kind":"EXCEL","name":"exports/conso.xlsx","bytes":9120,"uri":"s3://energie-demo/rapports/Rapport-energie/run-1/exports/conso.xlsx"},\
                {"kind":"LISTING","name":"listing.txt","uri":"s3://energie-demo/rapports/Rapport-energie/run-1/listing.txt"}]}
                """;
        Map<String, Object> results = RunResults.parse(log).orElseThrow();
        assertThat(results).containsEntry("exit_code", 0).containsEntry("warnings", 1);
        List<Map<String, Object>> outputs = (List<Map<String, Object>>) results.get("outputs");
        assertThat(outputs).hasSize(3);
        assertThat(outputs.get(0)).containsEntry("kind", "HTML").containsEntry("name", "rapport.html")
                .containsEntry("bytes", 18342).containsEntry("uri", "s3://energie-demo/rapports/Rapport-energie/run-1/rapport.html");
        assertThat(outputs.get(1)).containsEntry("name", "exports/conso.xlsx");
        assertThat(outputs.get(2)).containsEntry("kind", "LISTING").doesNotContainKey("bytes");

        // 200 sorties (le plafond de graal-sas) aux noms longs restent sous la borne de RunResults.
        StringBuilder many = new StringBuilder("GRAAL_RUN_RESULTS {\"exit_code\":0,\"outputs\":[");
        for (int i = 0; i < 200; i++) {
            many.append(i == 0 ? "" : ",").append("{\"kind\":\"CSV\",\"name\":\"exports/region_").append(i)
                    .append(".csv\",\"bytes\":1024,\"uri\":\"s3://energie-demo/rapports/Rapport-energie/run-1/exports/region_")
                    .append(i).append(".csv\"}");
        }
        many.append("]}");
        assertThat(many.length()).isLessThan(RunResults.MAX_BYTES);
        assertThat((List<?>) RunResults.parse(many.toString()).orElseThrow().get("outputs")).hasSize(200);
    }

    @Test
    @DisplayName("un horodatage de journal devant le marqueur ne gêne pas")
    void aPrefixedLineIsRead() {
        assertThat(RunResults.parse("2026-10-02T10:00:00Z GRAAL_RUN_RESULTS {\"type\":\"dask\",\"result\":42}\r\n"))
                .hasValueSatisfying(m -> assertThat(m).containsEntry("result", 42));
    }
}
