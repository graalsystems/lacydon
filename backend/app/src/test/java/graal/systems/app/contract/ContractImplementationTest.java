package graal.systems.app.contract;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Graph;
import graal.systems.system.json.CoreJacksonConfigurer;
import graal.systems.core.Error;
import graal.systems.core.Metadata;
import graal.systems.core.SharedErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le pendant de {@link ContractStabilityTest} : les arbitrages du S3 ne sont pas que des lignes de
 * YAML, ils doivent sortir du mapper reel — celui que {@code CoreBeans} configure, pas un
 * {@code JsonMapper} nu.
 */
class ContractImplementationTest {

    private final ObjectMapper objectMapper = buildMapper();

    private static ObjectMapper buildMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    // --- arbitrage 1 : le niveau champ ---------------------------------------------------------

    @Test
    @DisplayName("une erreur globale sort EXACTEMENT comme avant : pas de clef errors")
    void aGlobalErrorIsUnchangedOnTheWire() {
        String json = this.objectMapper.writeValueAsString(SharedErrorCodes.UNKNOWN.getError());

        assertThat(json).doesNotContain("errors");
    }

    @Test
    @DisplayName("MISSING_PARAMETER designe le champ fautif, code et message compris")
    void aMissingParameterNamesTheField() {
        Error error = SharedErrorCodes.MISSING_PARAMETER.getError("resource_id");

        assertThat(error.getErrors()).hasSize(1);
        assertThat(error.getErrors().get(0).getField()).isEqualTo("resource_id");
        assertThat(error.getErrors().get(0).getCode()).isEqualTo("MISSING_PARAMETER");
        assertThat(this.objectMapper.writeValueAsString(error))
                .contains("\"field\":\"resource_id\"");
        // Le message global ne change pas : un client qui ne lit que `message` ne voit rien passer.
        assertThat(error.getMessage()).isEqualTo("Parameter resource_id is mandatory");
    }

    @Test
    @DisplayName("WRONG_TYPE_PARAMETER aussi, et sans perdre ses autres arguments")
    void aWrongTypeParameterNamesTheField() {
        Error error = SharedErrorCodes.WRONG_TYPE_PARAMETER.getError("mode", "pyspark,pandas", "ray");

        assertThat(error.getErrors()).hasSize(1);
        assertThat(error.getErrors().get(0).getField()).isEqualTo("mode");
        assertThat(error.getMessage()).contains("pyspark,pandas").contains("ray");
    }

    // --- arbitrage 3 : compatible_framework ----------------------------------------------------

    @Test
    @DisplayName("un graphe sans la clef ne gagne PAS le champ (addition invisible)")
    void aGraphWithoutTheKeyIsUnchanged() {
        Graph graph = new Graph();
        graph.setId("g1");

        assertThat(this.objectMapper.writeValueAsString(graph)).doesNotContain("compatible_framework");
        assertThat(graph.getCompatibleFramework()).isNull();
    }

    @Test
    @DisplayName("la map du legacy {framework: bool} se lit, et ne garde que les vrais")
    void theLegacyMapShapeIsRead() {
        Graph graph = new Graph();
        Metadata metadata = new Metadata();
        metadata.set("compatible_framework", Map.of("pyspark", true, "flink", false, "pandas", true));
        graph.setMetadata(metadata);

        assertThat(graph.getCompatibleFramework()).containsExactly("pandas", "pyspark");
        assertThat(this.objectMapper.writeValueAsString(graph)).contains("\"compatible_framework\"");
    }

    @Test
    @DisplayName("la liste rendue par le low-code se lit telle quelle")
    void theLowcodeListShapeIsRead() {
        Graph graph = new Graph();
        Metadata metadata = new Metadata();
        metadata.set("compatible_framework", List.of("pyspark", "pandas"));
        graph.setMetadata(metadata);

        assertThat(graph.getCompatibleFramework()).containsExactly("pandas", "pyspark");
    }

    @Test
    @DisplayName("un aller-retour par l'API conserve la valeur : le setter la reecrit dans metadata")
    void theValueSurvivesARoundTrip() {
        Graph graph = new Graph();
        graph.setCompatibleFramework(List.of("pyspark", "pandas"));

        // metadata est la seule colonne persistee (R2dbcGraphRepositoryAdapterImpl) : si la valeur
        // n'y arrivait pas, elle serait perdue au premier createGraph/updateGraph.
        assertThat(graph.getMetadata().any()).containsKey("compatible_framework");

        // Pose explicitement : l'ordre du client est conserve tel quel (seule la DERIVATION
        // depuis metadata trie, pour que deux lectures de la meme map soient comparables).
        Graph reread = this.objectMapper.readValue(this.objectMapper.writeValueAsString(graph), Graph.class);
        assertThat(reread.getCompatibleFramework()).containsExactly("pyspark", "pandas");
        assertThat(reread.getMetadata().any()).containsKey("compatible_framework");
    }

    // --- arbitrage 4 : Notification.vars -------------------------------------------------------

    @Test
    @DisplayName("Notification.vars se lie a une map, pas a une chaine — c'est le contrat qui etait faux")
    void notificationVarsIsAMap() {
        graal.systems.notification.Notification notification = this.objectMapper.readValue(
                "{\"to\":\"a@b.c\",\"subject\":\"s\",\"body\":\"b\",\"vars\":{\"projet\":\"previsions\",\"runs\":3}}",
                graal.systems.notification.Notification.class);

        assertThat(notification.getVars())
                .containsEntry("projet", "previsions")
                .containsEntry("runs", 3);
    }
}
