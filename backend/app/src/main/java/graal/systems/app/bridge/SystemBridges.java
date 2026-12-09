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
 * Le pont vers le domaine <strong>system</strong> (jobs et runs), lu par {@code code}.
 *
 * <h2>Pourquoi il existe</h2>
 * <p>Correctif du 2026-09-29 ({@code fix/lowcode-definition}) : l'init-container {@code low-code}
 * collait la définition du DAG — identifiants S3 compris — dans sa commande, lisible par
 * {@code kubectl get pod -o yaml} depuis {@code graal-run}, puis la renvoyait à
 * {@code POST /code?download}. Il n'envoie plus que la référence {@code (job_id, run_id)} de son
 * run ; {@code code} relit ici la définition <strong>stockée</strong> dans le job.</p>
 *
 * <h2>Sémantique</h2>
 * <ul>
 *   <li><strong>Identité</strong> : celle du jeton interne ({@link InternalCall}), comme tout pont.
 *       Le contrôle d'accès propre à cette lecture est fait par l'appelant
 *       ({@code CodeManager#downloadCodeForRun}) : seule l'identité DU job obtient son code — plus
 *       strict que {@code /job/read}, qu'un utilisateur du projet a aussi ;</li>
 *   <li><strong>Locataire</strong> : relu par le {@link TenantManagerInputPort} de system ;</li>
 *   <li><strong>Run</strong> : il doit appartenir au job ({@code findRunByJobIdAndRunId}) ; un job qui
 *       n'est pas low-code rend vide, donc 404 ;</li>
 *   <li><strong>Définition</strong> : celle FIGÉE dans les métadonnées du run au lancement, avec son
 *       empreinte, son identité et son mode — jamais la définition courante du job.</li>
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
     * Le run et sa définition FIGÉE au lancement (revue du 2026-09-30, point 3) : ni la définition
     * courante du job, ni son identité ou son mode courants. L'empreinte SHA-256 rangée à côté doit
     * correspondre, et la définition figée est revérifiée ({@link LowCodeCredentials#check}, point 6).
     * Tout écart rend VIDE : l'appelant répond le même 404 que pour un run inconnu (point 4).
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
        // Un run figé avant la règle, ou dont les métadonnées auraient été réécrites : refusé.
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
