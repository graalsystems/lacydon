package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.LineageRepositoryAdapter;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Un run qui ne déclare aucun événement OpenLineage (une image de client, job {@code docker}) : la plateforme
 * écrit le couple START puis COMPLETE ou FAIL de SON job, sans aucun jeu (2026-11-04). Un run qui déclare ses
 * événements n'en reçoit aucun de plus. Et les bornes relevées pour dbt.
 */
class LineagePlatformEventsTest {

    static final Instant CREATED = Instant.parse("2026-11-04T07:59:00Z");
    static final Instant STARTED = Instant.parse("2026-11-04T08:00:00Z");
    static final Instant FINISHED = Instant.parse("2026-11-04T08:05:00Z");

    Tenant tenant;
    Job job;
    JobRun run;
    LineageRepositoryAdapter repository;
    MetaRepositoryAdapter catalog;
    LineageManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant = new Tenant();
        this.tenant.setId("operateur");
        this.job = new Job();
        this.job.setId("job-extract");
        this.job.setName("c360-extract");
        this.job.setProjectId("client360");
        this.run = new JobRun();
        this.run.setId("6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f");
        this.run.setCreated(CREATED);
        this.run.setStartedAt(STARTED);
        this.run.setUpdated(FINISHED);
        this.repository = mock(LineageRepositoryAdapter.class);
        this.catalog = mock(MetaRepositoryAdapter.class);
        when(this.repository.saveEvent(any(), anyString(), any(), any(), anyString(), anyString(), any(), any(), anyString()))
                .thenReturn(Mono.empty());
        when(this.repository.saveRunLineage(any(), any(), any(), any(), anyString(), any(), anyList(), anyList())).thenReturn(Mono.empty());
        when(this.catalog.requestTechnicalSync(any())).thenReturn(Mono.empty());
        when(this.catalog.syncTable(any(), any())).thenReturn(Mono.empty());
        InstantFactory now = () -> FINISHED.plusSeconds(1);
        this.manager = new LineageManager(this.repository, this.catalog, mock(ObjectProvider.class), mock(RbacService.class), now);
    }

    @Test
    @DisplayName("run sans événement déclaré : START au démarrage, COMPLETE à la fin, job = (locataire, id du job), aucun jeu")
    void aRunWithoutDeclaredEventsGetsThePlatformPair() {
        this.manager.recordRun(this.tenant, this.job, this.run, "complete", Map.of()).block(Duration.ofSeconds(5));

        ArgumentCaptor<String> type = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> time = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(this.repository, times(2)).saveEvent(eq(this.tenant), anyString(), eq("client360"), eq("job-extract"),
                eq(this.run.getId()), type.capture(), time.capture(), eq(LineageManager.PLATFORM_PRODUCER), payload.capture());
        assertThat(type.getAllValues()).containsExactly("START", "COMPLETE");
        assertThat(time.getAllValues()).containsExactly(STARTED, FINISHED);
        assertThat(payload.getAllValues()).allSatisfy(p -> assertThat(p)
                .contains("\"namespace\":\"operateur\"").contains("\"name\":\"job-extract\"")
                .contains("\"runId\":\"6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f\"")
                .contains("\"inputs\":[]").contains("\"outputs\":[]"));
        // ni arête, ni jeu, ni catalogue : rien n'est inventé
        verify(this.repository, never()).saveRunLineage(any(), any(), any(), any(), anyString(), any(), anyList(), anyList());
        verify(this.catalog, never()).syncTable(any(), any());
    }

    @Test
    @DisplayName("run en échec : START puis FAIL ; un run jamais démarré part de sa création")
    void aFailedRunNeverStarted() {
        this.run.setStartedAt(null);
        List<Map<String, Object>> events = LineageManager.platformEvents(this.tenant, this.job, this.run, "failed", FINISHED);
        assertThat(events).extracting(e -> e.get("eventType")).containsExactly("START", "FAIL");
        assertThat(events).extracting(e -> e.get("eventTime")).containsExactly(CREATED.toString(), FINISHED.toString());
        assertThat(LineageManager.platformEvents(this.tenant, this.job, this.run, "killed", FINISHED)).isEmpty();
        assertThat(LineageManager.runUuid("c7l7-lin-run-1")).isEqualTo(LineageManager.runUuid("c7l7-lin-run-1"))
                .isNotEqualTo(LineageManager.runUuid("c7l7-lin-run-2")).hasSize(36);
    }

    @Test
    @DisplayName("run qui déclare ses événements (low-code, dbt) : les siens seulement, aucun couple de la plateforme")
    void declaredEventsWin() {
        Map<String, Object> event = Map.of("eventType", "COMPLETE", "eventTime", FINISHED.toString(), "producer", "https://graal.systems/runtime/dbt",
                "outputs", List.of(Map.of("namespace", "postgres://pg:5432", "name", "analytics.marts.dim_customers")));
        this.manager.recordRun(this.tenant, this.job, this.run, "complete", Map.of("openlineage", List.of(event))).block(Duration.ofSeconds(5));

        verify(this.repository, times(1)).saveEvent(any(), anyString(), any(), any(), anyString(), anyString(), any(), any(), anyString());
        verify(this.repository, never()).saveEvent(any(), anyString(), any(), any(), anyString(), anyString(), any(),
                eq(LineageManager.PLATFORM_PRODUCER), anyString());
        verify(this.repository).saveRunLineage(any(), any(), any(), any(), anyString(), any(), anyList(), anyList());
    }

    @Test
    @DisplayName("bornes relevées pour dbt : 500 événements, 1000 jeux par run")
    void boundsForDbt() {
        Map<String, LineageRepositoryAdapter.DatasetUse> datasets = new LinkedHashMap<>();
        List<Map<String, Object>> outputs = new java.util.ArrayList<>();
        for (int i = 0; i < 1200; i++) {
            outputs.add(Map.of("namespace", "postgres://pg:5432", "name", "analytics.marts.m" + i));
        }
        LineageManager.collect(outputs, "out", datasets, null);
        assertThat(datasets).hasSize(LineageManager.MAX_DATASETS).hasSize(1000);
        assertThat(LineageManager.MAX_EVENTS).isEqualTo(500);
    }
}
