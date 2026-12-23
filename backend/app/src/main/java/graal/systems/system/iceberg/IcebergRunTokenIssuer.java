package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.RunTokenIssuer;
import graal.systems.system.port.JobManagerInputPort;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Run tokens, for the MLflow proxy (ADR 0042 §2): the SAME as those of the Iceberg facade
 * (same key, same verification by {@link RunTokenAuthenticator}), issued under the same rule — the caller
 * is the job's identity, the run is running — plus one: the job belongs to the targeted project.
 */
public class IcebergRunTokenIssuer implements RunTokenIssuer {

    private final RunTokens tokens;
    private final JobManagerInputPort jobs;

    public IcebergRunTokenIssuer(RunTokens tokens, JobManagerInputPort jobs) {
        this.tokens = tokens;
        this.jobs = jobs;
    }

    @Override
    public Mono<String> issue(Tenant tenant, String projectId, String jobId, String runId) {
        if (this.tokens == null) {
            return Mono.error(new FeatureDisabledException("run-token"));
        }
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(auth -> {
                    String clientId = IcebergRestHandler.callerClientId(auth);
                    if (clientId == null) {
                        return Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("only the identity of the job can obtain a run token"));
                    }
                    return SystemAuthentications.runAsSystem(
                                    this.jobs.findJobByJobId(tenant, jobId)
                                            .filter(job -> clientId.equals(job.getIdentityId()) && projectId.equals(job.getProjectId()))
                                            .flatMap(job -> this.jobs.findRunByJobIdAndRunId(tenant, jobId, runId)
                                                    .filter(run -> RunTokenAuthenticator.acceptable(run, job, Instant.now(), Instant.now()))),
                                    tenant.getId(), null)
                            .map(run -> this.tokens.issue(tenant.getId(), jobId, runId, clientId, Instant.now()))
                            .switchIfEmpty(Mono.error(() -> SharedErrorCodes.UNAUTHORIZED.wrapAsException(
                                    "no running run %s of a job of this identity in this project".formatted(runId))));
                })
                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.UNAUTHORIZED.wrapAsException("not authenticated")));
    }
}
