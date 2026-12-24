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
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.system.GitLibrary;
import graal.systems.system.GitRepositories;
import graal.systems.system.Job;
import graal.systems.system.StandardErrorCodes;

/**
 * The git password of a job that pulls its code from a repository ({@code options.repository.password}: {@code
 * sas},
 * and {@code dlt} since ADR 0110 — {@link GitRepositories}) is SEALED when the job is written (ADR 0015, tenant
 * key, associated data = the job): the database, the search index, the activity feed and every read of the job
 * ({@code GET /jobs/{id}}, list, run with its job) carry only {@code enc:v1:…}, never the clear text. The
 * scheduler
 * opens it at launch and hands it to the run's Secret only ({@code GRAAL_GIT_PASSWORD}, ADR 0025).
 *
 * <p>The {@code database-migration} job still stores its own in clear text (and returns it on read): this one
 * does better,
 * without changing the contract — a value read back and sent as is (PATCH, edit form) stays sealed;
 * a sealed value of ANOTHER job (or another tenant) does not open under this job: explicit 400.</p>
 */
final class SasGitPasswords {

    private SasGitPasswords() {
    }

    /** Seals the password of the job's repository (or checks that an already sealed value really is its own). */
    static void seal(TenantSecretStore store, Tenant tenant, String jobId, Job job) {
        if (store == null || jobId == null || job.getOptions() == null) {
            return;
        }
        GitLibrary repository = GitRepositories.of(job.getOptions()).orElse(null);
        GitRepositories.password(job.getOptions()).ifPresent(password -> {
            String key = GitRepositories.passwordKey(jobId);
            if (store.isSealed(password)) {
                try {
                    store.open(tenant, key, password);
                } catch (RuntimeException e) {
                    throw StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                            "options.repository.password: sealed value of another job, enter it again");
                }
                return;
            }
            repository.setPassword(store.seal(tenant, key, password));
        });
    }
}
