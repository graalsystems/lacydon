package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Lot L3 : le pod a disparu, le journal conservé en base prend le relais (première page seulement). */
class RemoteLoggingManagerTest {

    private final Tenant tenant = new Tenant();
    private final Job job = new Job();
    private final JobRun run = new JobRun();
    private JobSchedulerAdapter scheduler;
    private RunRetentionManagerInputPort retention;
    private RemoteLoggingManager manager;

    @BeforeEach
    void setUp() {
        this.tenant.setId("t-1");
        this.job.setId("job-1");
        this.run.setId("run-1");
        this.scheduler = Mockito.mock(JobSchedulerAdapter.class);
        this.retention = Mockito.mock(RunRetentionManagerInputPort.class);
        RemoteLoggingProperties properties = new RemoteLoggingProperties();
        properties.getFallback().setEnabled(true); // lecture par le pod, comme en mono-namespace
        // L'archive S3 (#164) ne sert qu'un run FINI ; vide ici, pour mesurer le repli sur la base (lot L3).
        RunLogArchiver archiver = Mockito.mock(RunLogArchiver.class);
        Mockito.when(archiver.page(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any())).thenReturn(reactor.core.publisher.Mono.empty());
        this.manager = new RemoteLoggingManager(List.of(), this.scheduler, null, null, null, properties, this.retention, archiver);
    }

    private static PagedLogs page(String... messages) {
        PagedLogs page = new PagedLogs();
        page.setLogs(java.util.Arrays.stream(messages).map(m -> {
            LogEntry e = new LogEntry();
            e.setMessage(m);
            return e;
        }).toList());
        return page;
    }

    private void retained(PagedLogs page) {
        Mockito.when(this.retention.findLogs(this.tenant, this.run)).thenReturn(page == null ? Mono.empty() : Mono.just(page));
    }

    @Test
    @DisplayName("pod disparu (rien du pod) : le journal conservé")
    void podGoneFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.empty());
        PagedLogs stored = page("fin conservée");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("pod présent mais journal vide : le journal conservé")
    void emptyPodLogFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(page()));
        PagedLogs stored = page("fin conservée");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("pod présent mais journal vide et rien de conservé : la page vide du pod")
    void emptyEverywhereKeepsThePodPage() {
        PagedLogs empty = page();
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(empty));
        retained(null);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(empty).verifyComplete();
    }

    @Test
    @DisplayName("erreur de lecture du pod : le journal conservé")
    void podErrorFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null))
                .thenReturn(Mono.error(new IllegalStateException("pod collecté")));
        PagedLogs stored = page("fin conservée");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("erreur du pod et rien de conservé : l'erreur d'origine est rendue")
    void podErrorWithNothingStoredKeepsTheOriginalError() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null))
                .thenReturn(Mono.error(new IllegalStateException("pod collecté")));
        retained(null);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null))
                .expectErrorSatisfies(e -> assertThat(e).hasMessage("pod collecté"))
                .verify();
    }

    @Test
    @DisplayName("pod présent avec des lignes : la base n'est pas lue")
    void livePodWins() {
        PagedLogs live = page("ligne vivante");
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(live));

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(live).verifyComplete();

        Mockito.verifyNoInteractions(this.retention);
    }

    @Test
    @DisplayName("avec un curseur (page suivante) : jamais de repli, le journal n'est pas rejoué")
    void cursorNeverFallsBack() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, "c")).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, "c")).verifyComplete();

        Mockito.verifyNoInteractions(this.retention);
    }
}
