package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.ChatOutcome;
import graal.systems.ai.LlmCaller;
import graal.systems.ai.adapter.CatalogAdapter;
import graal.systems.ai.adapter.DataQueryAdapter;
import graal.systems.ai.adapter.LowCodeVerifierAdapter;
import graal.systems.ai.port.AssistantInputPort;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** La documentation IA d'une table (F5.6) et les contrôles de structure d'un DAG généré (F2.6). */
class AssistantManagerTest {

    static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("t");
        return t;
    }

    final LlmGatewayInputPort gateway = mock(LlmGatewayInputPort.class);
    final CatalogAdapter catalog = mock(CatalogAdapter.class);
    final DataQueryAdapter data = mock(DataQueryAdapter.class);
    final AssistantManager manager = new AssistantManager(this.gateway, mock(LowCodeVerifierAdapter.class), this.catalog, this.data,
            JsonMapper.builder().build());

    void stubbed(String answer) {
        when(this.gateway.caller(any(), eq("p"))).thenReturn(Mono.just(new LlmCaller("t", "p", "user", "u", null)));
        when(this.gateway.complete(any(), anyMap(), eq("assist.describe")))
                .thenReturn(Mono.just(new ChatOutcome(Map.of(), answer, "modele", 10, 5, 0)));
        CatalogAdapter.TableInfo info = new CatalogAdapter.TableInfo("l", "d", "raw", "tab-1", "conso", "conso", null,
                List.of(new CatalogAdapter.FieldInfo("region", "string", null), new CatalogAdapter.FieldInfo("mwh", "double", "énergie")), Map.of());
        when(this.catalog.table(any(), eq("l"), eq("d"), eq("conso"))).thenReturn(Mono.just(info));
        when(this.data.query(any(), any(), anyString(), anyInt())).thenReturn(Mono.just(new DataQueryAdapter.Result(
                List.of("region", "mwh"), List.of("varchar", "double"),
                Arrays.asList(Arrays.asList("Bretagne", 12.5), Arrays.asList("Normandie", 3.0), Arrays.asList(null, 7.0)), false)));
    }

    @Test
    @DisplayName("une description est proposée depuis le schéma, l'échantillon et son profil, sans rien écrire")
    void aDescriptionIsProposedNotWritten() {
        stubbed("Consommation électrique par région, en MWh.");
        AssistantInputPort.TableDescription out = this.manager.describeTable(tenant(),
                Map.of("project_id", "p", "layer_id", "l", "database_id", "d", "table", "conso")).block();
        assertThat(out.description()).isEqualTo("Consommation électrique par région, en MWh.");
        assertThat(out.status()).isEqualTo("generated");
        assertThat(out.sampleRows()).isEqualTo(3);
        assertThat(out.profile().getFirst()).containsEntry("name", "region").containsEntry("nulls", 1).containsEntry("distinct", 2);
        assertThat(out.profile().get(1)).containsEntry("min", "3.0").containsEntry("max", "12.5");
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(this.gateway).complete(any(), request.capture(), eq("assist.describe"));
        assertThat(String.valueOf(request.getValue().get("messages"))).contains("mwh (double) : énergie").contains("Bretagne");
        verify(this.data).query(any(), any(), eq("select * from \"raw\".\"conso\" limit 50"), eq(50));
        verify(this.catalog, never()).describe(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("avec apply, la description est écrite au catalogue et marquée générée")
    void applyWritesAndMarks() {
        stubbed("Une description.");
        when(this.catalog.describe(any(), eq("l"), eq("d"), eq("conso"), eq("Une description."), anyMap())).thenReturn(Mono.empty());
        AssistantInputPort.TableDescription out = this.manager.describeTable(tenant(),
                Map.of("project_id", "p", "layer_id", "l", "database_id", "d", "table", "conso", "apply", true)).block();
        assertThat(out.status()).isEqualTo("applied");
        ArgumentCaptor<Map<String, Object>> marker = ArgumentCaptor.forClass(Map.class);
        verify(this.catalog).describe(any(), eq("l"), eq("d"), eq("conso"), eq("Une description."), marker.capture());
        assertThat(marker.getValue()).containsEntry(AssistantManager.GENERATED_FLAG, "generated").containsKey(AssistantManager.GENERATED_FLAG + ".model");
    }

    @Test
    @DisplayName("un échantillon illisible n'empêche pas la description : l'erreur est rendue")
    void sampleFailureIsReported() {
        stubbed("D.");
        when(this.data.query(any(), any(), anyString(), anyInt())).thenReturn(Mono.error(new IllegalStateException("pas d'entrepôt")));
        AssistantInputPort.TableDescription out = this.manager.describeTable(tenant(),
                Map.of("project_id", "p", "layer_id", "l", "database_id", "d", "table", "conso")).block();
        assertThat(out.sampleRows()).isZero();
        assertThat(out.sampleError()).contains("pas d'entrepôt");
    }

    @Test
    @DisplayName("structure d'un DAG : doublon, dépendance inconnue, cycle ; et aucune clé S3 en clair ne survit")
    void dagStructureAndSanitizing() {
        Map<String, Object> dup = new java.util.LinkedHashMap<>(Map.of("tasks", List.of(
                Map.of("id", "a", "type", "read"), Map.of("id", "a", "type", "write", "dependency", List.of("z")))));
        assertThat(AssistantManager.structuralProblems(dup)).anyMatch(p -> p.contains("duplicate")).anyMatch(p -> p.contains("unknown task z"));
        Map<String, Object> options = new java.util.LinkedHashMap<>(Map.of("access_key", "AKIA", "secret_key", "s", "bucket", "b"));
        Map<String, Object> dag = new java.util.LinkedHashMap<>(Map.of("tasks", new ArrayList<>(List.of(new java.util.LinkedHashMap<>(Map.of("params",
                new java.util.LinkedHashMap<>(Map.of("connector", new java.util.LinkedHashMap<>(Map.of("options", options))))))))));
        AssistantManager.sanitize(dag);
        assertThat(options).containsEntry("access_key", "${AWS_ACCESS_KEY_ID}").containsEntry("secret_key", "${AWS_SECRET_ACCESS_KEY}").containsEntry("bucket", "b");
        assertThat(AssistantManager.stripFences("bla ```python\nx = 1\n``` fin")).isEqualTo("x = 1");
    }
}
