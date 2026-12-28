package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Endpoint;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.Stream;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RemoteLoggingManagerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Lot L3: the pod is gone, the log kept in the database takes over (first page only). */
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
        properties.getFallback().setEnabled(true); // read through the pod, as in single-namespace mode
        // The S3 archive (#164) only serves a FINISHED run; empty here, to measure the fallback to the database (lot L3).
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
    @DisplayName("pod gone (nothing from the pod): the kept log")
    void podGoneFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.empty());
        PagedLogs stored = page("end kept");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("pod present but empty log: the kept log")
    void emptyPodLogFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(page()));
        PagedLogs stored = page("end kept");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("pod present but empty log and nothing kept: the pod's empty page")
    void emptyEverywhereKeepsThePodPage() {
        PagedLogs empty = page();
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(empty));
        retained(null);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(empty).verifyComplete();
    }

    @Test
    @DisplayName("pod read error: the kept log")
    void podErrorFallsBackToTheRetainedLog() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null))
                .thenReturn(Mono.error(new IllegalStateException("pod collected")));
        PagedLogs stored = page("end kept");
        retained(stored);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(stored).verifyComplete();
    }

    @Test
    @DisplayName("pod error and nothing kept: the original error is returned")
    void podErrorWithNothingStoredKeepsTheOriginalError() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null))
                .thenReturn(Mono.error(new IllegalStateException("pod collected")));
        retained(null);

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null))
                .expectErrorSatisfies(e -> assertThat(e).hasMessage("pod collected"))
                .verify();
    }

    @Test
    @DisplayName("pod present with lines: the database is not read")
    void livePodWins() {
        PagedLogs live = page("live line");
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, null)).thenReturn(Mono.just(live));

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, null)).expectNext(live).verifyComplete();

        Mockito.verifyNoInteractions(this.retention);
    }

    @Test
    @DisplayName("a log kept by a logging service: read for somebody who has read the resource, and does not read its infrastructure")
    void theInfrastructureIsNotAskedOfTheReader() {
        Infrastructure infrastructure = new Infrastructure();
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Mockito.when(infrastructures.findInfrastructureById(this.tenant, "infra-1")).thenReturn(ReactiveSecurityContextHolder.getContext()
                .flatMap(context -> SystemAuthentications.isSystem(context.getAuthentication()) ? Mono.just(infrastructure)
                        : Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/infrastructure/read"))));
        this.run.setInfrastructureId("infra-1");
        Workspace workspace = new Workspace();
        workspace.setInfrastructureId("infra-1");
        Endpoint endpoint = new Endpoint();
        endpoint.setInfrastructureId("infra-1");
        Stream stream = new Stream();
        stream.setInfrastructureId("infra-1");
        DataWarehouse warehouse = new DataWarehouse();
        warehouse.setInfrastructureId("infra-1");
        PagedLogs kept = page("line of the logging service");
        RemoteLoggingManagerAdapter service = Mockito.mock(RemoteLoggingManagerAdapter.class);
        Mockito.when(service.isSupported(this.tenant, infrastructure)).thenReturn(true);
        Mockito.when(service.getLogs(this.tenant, this.job, this.run, infrastructure, null)).thenReturn(Mono.just(kept));
        Mockito.when(service.getLogs(this.tenant, workspace, infrastructure, null)).thenReturn(Mono.just(kept));
        Mockito.when(service.getLogs(this.tenant, endpoint, infrastructure, null)).thenReturn(Mono.just(kept));
        Mockito.when(service.getLogs(this.tenant, stream, infrastructure, null)).thenReturn(Mono.just(kept));
        Mockito.when(service.getLogs(this.tenant, warehouse, infrastructure, null)).thenReturn(Mono.just(kept));
        RemoteLoggingManager remote = new RemoteLoggingManager(List.of(service), this.scheduler, null, infrastructures, null,
                new RemoteLoggingProperties(), this.retention, Mockito.mock(RunLogArchiver.class));

        Map<String, Mono<PagedLogs>> logs = Map.of(
                "run", remote.getLogs(this.tenant, this.job, this.run, null),
                "workspace", remote.getLogs(this.tenant, workspace, null),
                "endpoint", remote.getLogs(this.tenant, endpoint, null),
                "stream", remote.getLogs(this.tenant, stream, null),
                "warehouse", remote.getLogs(this.tenant, warehouse, null));
        logs.forEach((what, log) -> StepVerifier.create(log.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new InternalAuthentication("t-1", AuthenticationType.USER, null, "claire", List.of(), false, null))))
                .as(what).expectNext(kept).verifyComplete());
    }

    @Test
    @DisplayName("with a cursor (next page): never a fallback, the log is not replayed")
    void cursorNeverFallsBack() {
        Mockito.when(this.scheduler.getLogs(this.tenant, this.job, this.run, "c")).thenReturn(Mono.empty());

        StepVerifier.create(this.manager.getLogs(this.tenant, this.job, this.run, "c")).verifyComplete();

        Mockito.verifyNoInteractions(this.retention);
    }
}
