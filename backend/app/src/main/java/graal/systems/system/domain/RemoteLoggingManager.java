package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Runtime;
import graal.systems.system.*;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RemoteLoggingManagerAdapter;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RemoteLoggingManager implements LoggingManagerInputPort {

    private final List<RemoteLoggingManagerAdapter> remoteLoggingManagerAdapters;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    private final JobManagerInputPort jobManagerInputPort;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final DeviceManagerInputPort deviceManagerInputPort;
    private final RemoteLoggingProperties remoteLoggingProperties;
    /** Lot L3 : la fin du journal conservée en base, quand le pod n'est plus là. */
    private final RunRetentionManagerInputPort runRetentionManagerInputPort;
    private final RunLogArchiver runLogArchiver;

    /**
     * Les devices, sans contrôle de droit : l'appelant a déjà lu le job et le run (JobHandler). Par
     * CHAMP et facultatif (ADR 0085) : les journaux d'un device en mode agent sont ceux qu'il a ENVOYÉS
     * ({@code s_system.device_run_log}), il n'y a pas d'apiserver où les lire.
     */
    @lombok.Setter
    @Autowired(required = false)
    private graal.systems.system.adapter.DeviceRepositoryAdapter deviceRepositoryAdapter;

    /**
     * Lot L3 (ADR 0083 §4) : le pod s'il existe, la base sinon — même contrat, mêmes droits (la route a
     * déjà lu le job et le run). Le repli ne joue qu'à la PREMIÈRE page (sans curseur) : avec un curseur, le
     * client a déjà lu ce que le pod avait ; un pod disparu entre deux sondages ne rejoue pas le journal.
     * Une erreur de lecture du pod (infrastructure retirée, pod collecté) retombe aussi sur la base ; si la
     * base n'a rien, l'erreur d'origine est rendue.
     */
    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        if (StringUtils.isNotBlank(cursor)) {
            return liveLogs(tenant, job, jobRun, cursor);
        }
        Mono<PagedLogs> stored = Mono.defer(() -> this.runRetentionManagerInputPort.findLogs(tenant, jobRun));
        return liveLogs(tenant, job, jobRun, cursor)
                .flatMap(page -> page.getLogs() == null || page.getLogs().isEmpty() ? stored.defaultIfEmpty(page) : Mono.just(page))
                .switchIfEmpty(stored)
                .onErrorResume(e -> stored.switchIfEmpty(Mono.error(e)));
    }

    private Mono<PagedLogs> liveLogs(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        if (StringUtils.isNotBlank(jobRun.getDeviceId()) && StringUtils.isBlank(jobRun.getInfrastructureId())
                && this.deviceRepositoryAdapter != null) {
            return this.deviceRepositoryAdapter.findDeviceById(tenant, jobRun.getDeviceId())
                    .map(java.util.Optional::of)
                    .defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(device -> device.isPresent() && DeviceModes.isAgent(device.get())
                            ? shippedLogs(tenant, job, jobRun, device.get(), cursor)
                            : logsOf(tenant, job, jobRun, cursor));
        }
        return logsOf(tenant, job, jobRun, cursor);
    }

    /** Un device agent : l'adaptateur qui le supporte ({@code DeviceShippedLogsAdapter}), même pagination. */
    private Mono<PagedLogs> shippedLogs(Tenant tenant, Job job, JobRun jobRun, Device device, String cursor) {
        return this.remoteLoggingManagerAdapters.stream()
                .filter(e -> e.isSupported(tenant, device))
                .findFirst()
                .map(adapter -> adapter.getLogs(tenant, job, jobRun, device, cursor))
                .orElseGet(() -> Mono.error(StandardErrorCodes.EDGE_DISABLED.wrapAsException("no shipped-logs adapter in this process")));
    }

    private Mono<PagedLogs> logsOf(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        if (this.remoteLoggingProperties.getFallback().isEnabled()) {
            // Run fini : son archive d'abord (plus complète que ce que Kubernetes garde encore, et
            // seule source une fois les pods partis), sinon le direct.
            Mono<PagedLogs> live = Mono.defer(() -> this.jobSchedulerAdapter.getLogs(tenant, job, jobRun, cursor));
            return JobManager.TERMINAL.contains(String.valueOf(jobRun.getStatus()).toLowerCase(java.util.Locale.ROOT))
                    ? this.runLogArchiver.page(tenant, job, jobRun, cursor).switchIfEmpty(live)
                    : live;
        }


        String infrastructureId = jobRun.getInfrastructureId();
        String deviceId = jobRun.getDeviceId();

        Mono<? extends WithTargetAndMetadata> withTargetAndMetadata;
        if (StringUtils.isNotBlank(infrastructureId)) {
            withTargetAndMetadata = this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId);
        } else if (StringUtils.isNotBlank(deviceId)) {
            withTargetAndMetadata = this.deviceManagerInputPort.findDeviceById(tenant, deviceId);
        } else {
            return Mono.error(new RuntimeException("Need at least an infrastructure or a device"));
        }

        return withTargetAndMetadata
                .flatMap(i -> {
                    RemoteLoggingManagerAdapter remoteLoggingManagerAdapter = this.remoteLoggingManagerAdapters.stream()
                            .filter(e -> e.isSupported(tenant, i))
                            .findFirst()
                            .orElseThrow(() -> StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                    return remoteLoggingManagerAdapter.getLogs(tenant, job, jobRun, i, cursor);
                });
    }

    @Override
    public Flux<LogStreamEvent> streamLogs(Tenant tenant, Job job, JobRun jobRun, String cursor) {
        return RunLogStream.of(cursor,
                c -> getLogs(tenant, job, jobRun, c),
                () -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, job.getId(), jobRun.getId()).map(r -> java.util.Objects.requireNonNullElse(r.getStatus(), "pending")),
                JobManager.TERMINAL);
    }

    @Override
    public Mono<List<LogEntry>> fullLog(Tenant tenant, Job job, JobRun jobRun) {
        return this.runLogArchiver.fullLog(tenant, job, jobRun);
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Workspace workspace, String cursor) {
        if (this.remoteLoggingProperties.getFallback().isEnabled()) {
            return Mono.empty();
        }

        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, workspace.getInfrastructureId())
                .flatMap(i -> {
                    RemoteLoggingManagerAdapter remoteLoggingManagerAdapter = this.remoteLoggingManagerAdapters.stream()
                            .filter(e -> e.isSupported(tenant, i))
                            .findFirst()
                            .orElseThrow(() -> StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                    return remoteLoggingManagerAdapter.getLogs(tenant, workspace, i, cursor);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Endpoint endpoint, String cursor) {
        if (this.remoteLoggingProperties.getFallback().isEnabled()) {
            return Mono.empty();
        }

        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, endpoint.getInfrastructureId())
                .flatMap(i -> {
                    RemoteLoggingManagerAdapter remoteLoggingManagerAdapter = this.remoteLoggingManagerAdapters.stream()
                            .filter(e -> e.isSupported(tenant, i))
                            .findFirst()
                            .orElseThrow(() -> StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                    return remoteLoggingManagerAdapter.getLogs(tenant, endpoint, i, cursor);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Stream stream, String cursor) {
        if (this.remoteLoggingProperties.getFallback().isEnabled()) {
            return Mono.empty();
        }

        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, stream.getInfrastructureId())
                .flatMap(i -> {
                    RemoteLoggingManagerAdapter remoteLoggingManagerAdapter = this.remoteLoggingManagerAdapters.stream()
                            .filter(e -> e.isSupported(tenant, i))
                            .findFirst()
                            .orElseThrow(() -> StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                    return remoteLoggingManagerAdapter.getLogs(tenant, stream, i, cursor);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, String cursor) {
        if (this.remoteLoggingProperties.getFallback().isEnabled()) {
            return Mono.empty();
        }

        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .flatMap(i -> {
                    RemoteLoggingManagerAdapter remoteLoggingManagerAdapter = this.remoteLoggingManagerAdapters.stream()
                            .filter(e -> e.isSupported(tenant, i))
                            .findFirst()
                            .orElseThrow(() -> StandardErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException());
                    return remoteLoggingManagerAdapter.getLogs(tenant, dataWarehouse, i, cursor);
                });
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, Runtime runtime, JobRun jobRun, String cursor) {
        return this.jobManagerInputPort.findJobByJobId(tenant, runtime.getJobId())
                .flatMap(job -> getLogs(tenant, job, jobRun, cursor));
    }
}
