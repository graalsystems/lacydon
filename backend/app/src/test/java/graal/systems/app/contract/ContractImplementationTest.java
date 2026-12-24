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
 * The counterpart of {@link ContractStabilityTest}: the S3 decisions are not only lines of
 * YAML, they must come out of the real mapper — the one {@code CoreBeans} configures, not a bare
 * {@code JsonMapper}.
 */
class ContractImplementationTest {

    private final ObjectMapper objectMapper = buildMapper();

    private static ObjectMapper buildMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        return builder.build();
    }

    // --- decision 1: the field level -----------------------------------------------------------

    @Test
    @DisplayName("a global error comes out EXACTLY as before: no errors key")
    void aGlobalErrorIsUnchangedOnTheWire() {
        String json = this.objectMapper.writeValueAsString(SharedErrorCodes.UNKNOWN.getError());

        assertThat(json).doesNotContain("errors");
    }

    @Test
    @DisplayName("MISSING_PARAMETER designates the faulty field, code and message included")
    void aMissingParameterNamesTheField() {
        Error error = SharedErrorCodes.MISSING_PARAMETER.getError("resource_id");

        assertThat(error.getErrors()).hasSize(1);
        assertThat(error.getErrors().get(0).getField()).isEqualTo("resource_id");
        assertThat(error.getErrors().get(0).getCode()).isEqualTo("MISSING_PARAMETER");
        assertThat(this.objectMapper.writeValueAsString(error))
                .contains("\"field\":\"resource_id\"");
        // The global message does not change: a client that only reads `message` sees nothing.
        assertThat(error.getMessage()).isEqualTo("Parameter resource_id is mandatory");
    }

    @Test
    @DisplayName("WRONG_TYPE_PARAMETER too, and without losing its other arguments")
    void aWrongTypeParameterNamesTheField() {
        Error error = SharedErrorCodes.WRONG_TYPE_PARAMETER.getError("mode", "pyspark,pandas", "ray");

        assertThat(error.getErrors()).hasSize(1);
        assertThat(error.getErrors().get(0).getField()).isEqualTo("mode");
        assertThat(error.getMessage()).contains("pyspark,pandas").contains("ray");
    }

    // --- arbitrage 3 : compatible_framework ----------------------------------------------------

    @Test
    @DisplayName("a graph without the key does NOT gain the field (invisible addition)")
    void aGraphWithoutTheKeyIsUnchanged() {
        Graph graph = new Graph();
        graph.setId("g1");

        assertThat(this.objectMapper.writeValueAsString(graph)).doesNotContain("compatible_framework");
        assertThat(graph.getCompatibleFramework()).isNull();
    }

    @Test
    @DisplayName("the legacy map {framework: bool} is read, and keeps only the true ones")
    void theLegacyMapShapeIsRead() {
        Graph graph = new Graph();
        Metadata metadata = new Metadata();
        metadata.set("compatible_framework", Map.of("pyspark", true, "flink", false, "pandas", true));
        graph.setMetadata(metadata);

        assertThat(graph.getCompatibleFramework()).containsExactly("pandas", "pyspark");
        assertThat(this.objectMapper.writeValueAsString(graph)).contains("\"compatible_framework\"");
    }

    @Test
    @DisplayName("the list returned by low-code is read as it is")
    void theLowcodeListShapeIsRead() {
        Graph graph = new Graph();
        Metadata metadata = new Metadata();
        metadata.set("compatible_framework", List.of("pyspark", "pandas"));
        graph.setMetadata(metadata);

        assertThat(graph.getCompatibleFramework()).containsExactly("pandas", "pyspark");
    }

    @Test
    @DisplayName("a round trip through the API keeps the value: the setter writes it back into metadata")
    void theValueSurvivesARoundTrip() {
        Graph graph = new Graph();
        graph.setCompatibleFramework(List.of("pyspark", "pandas"));

        // metadata is the only persisted column (R2dbcGraphRepositoryAdapterImpl): if the value
        // did not get there, it would be lost at the first createGraph/updateGraph.
        assertThat(graph.getMetadata().any()).containsKey("compatible_framework");

        // Set explicitly: the client's order is kept as is (only the DERIVATION
        // from metadata sorts, so that two reads of the same map are comparable).
        Graph reread = this.objectMapper.readValue(this.objectMapper.writeValueAsString(graph), Graph.class);
        assertThat(reread.getCompatibleFramework()).containsExactly("pyspark", "pandas");
        assertThat(reread.getMetadata().any()).containsKey("compatible_framework");
    }

    // --- arbitrage 4 : Notification.vars -------------------------------------------------------

    @Test
    @DisplayName("Notification.vars binds to a map, not a string — it was the contract that was wrong")
    void notificationVarsIsAMap() {
        graal.systems.notification.Notification notification = this.objectMapper.readValue(
                "{\"to\":\"a@b.c\",\"subject\":\"s\",\"body\":\"b\",\"vars\":{\"projet\":\"previsions\",\"runs\":3}}",
                graal.systems.notification.Notification.class);

        assertThat(notification.getVars())
                .containsEntry("projet", "previsions")
                .containsEntry("runs", 3);
    }
}
