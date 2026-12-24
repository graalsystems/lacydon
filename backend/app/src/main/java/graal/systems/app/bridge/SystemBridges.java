package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.adapter.LowCodeRunRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * The bridge to the <strong>system</strong> domain (jobs and runs), read by {@code code}.
 *
 * <h2>Why it exists</h2>
 * <p>Fix of 2026-09-29 ({@code fix/lowcode-definition}): the {@code low-code} init container
 * pasted the DAG definition — S3 credentials included — into its command, readable through
 * {@code kubectl get pod -o yaml} from {@code graal-run}, then sent it back to
 * {@code POST /code?download}. It now only sends the {@code (job_id, run_id)} reference of its
 * run; {@code code} re-reads here the definition <strong>stored</strong> in the job.</p>
 *
 * <h2>Semantics</h2>
 * <ul>
 *   <li><strong>Identity</strong>: that of the internal token ({@link InternalCall}), like every bridge.
 *       The access check specific to this read is done by the caller
 *       ({@code CodeManager#downloadCodeForRun}): only the identity OF the job gets its code — stricter
 *       than {@code /job/read}, which a project user also has;</li>
 *   <li><strong>Tenant</strong>: re-read by system's {@link TenantManagerInputPort};</li>
 *   <li><strong>Run</strong>: it must belong to the job ({@code findRunByJobIdAndRunId}); a job that
 *       is not low-code returns empty, hence 404;</li>
 *   <li><strong>Definition</strong>: the one FROZEN in the run metadata at launch, with its
 *       digest, its identity and its mode — never the current definition of the job.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class SystemBridges {

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final JobManagerInputPort jobs;

    public SystemBridges(InternalCall internalCall, TenantManagerInputPort tenants, JobManagerInputPort jobs) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.jobs = jobs;
    }

    /**
     * The run and its definition FROZEN at launch (review of 2026-09-30, point 3): neither the current
     * definition of the job, nor its current identity or mode. The SHA-256 digest stored alongside must
     * match, and the frozen definition is re-checked ({@link LowCodeCredentials#check}, point 6).
     * Any discrepancy returns EMPTY: the caller answers the same 404 as for an unknown run (point 4).
     */
    Mono<LowCodeRunRepositoryAdapter.LowCodeRun> findLowCodeRun(Tenant tenant, String jobId, String runId) {
        return this.internalCall.as(tenant.getId(), this.tenants.findTenantById(tenant.getId())
                .flatMap(t -> this.jobs.findJobByJobId(t, jobId)
                        .filter(job -> job.getOptions() instanceof LowCodeOptions)
                        .flatMap(job -> this.jobs.findRunByJobIdAndRunId(t, jobId, runId)))
                .flatMap(run -> Mono.justOrEmpty(frozen(run))));
    }

    static java.util.Optional<LowCodeRunRepositoryAdapter.LowCodeRun> frozen(JobRun run) {
        Map<String, Object> m = run.getMetadata() == null ? Map.of() : run.getMetadata().any();
        if (!(m.get(LowCodeCredentials.RUN_DEFINITION) instanceof String definition)
                || !(m.get(LowCodeCredentials.RUN_DEFINITION_SHA256) instanceof String sha256)
                || !MessageDigest.isEqual(sha256.getBytes(StandardCharsets.UTF_8),
                        LowCodeCredentials.sha256(definition).getBytes(StandardCharsets.UTF_8))) {
            return java.util.Optional.empty();
        }
        // A run frozen before the rule, or whose metadata would have been rewritten: refused.
        LowCodeCredentials.check(LowCodeCredentials.parse(definition), "run definition");
        Object identity = m.get(LowCodeCredentials.RUN_IDENTITY);
        Object mode = m.get(LowCodeCredentials.RUN_MODE);
        return java.util.Optional.of(new LowCodeRunRepositoryAdapter.LowCodeRun(
                identity == null ? null : identity.toString(), mode == null ? null : mode.toString(), definition));
    }

    @Bean
    public LowCodeRunRepositoryAdapter codeLowCodeRunRepositoryBridge() {
        return SystemBridges.this::findLowCodeRun;
    }
}
