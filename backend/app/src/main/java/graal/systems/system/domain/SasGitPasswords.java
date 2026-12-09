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
 * Le mot de passe git d'un job qui tire son code d'un dépôt ({@code options.repository.password} : {@code sas},
 * et {@code dlt} depuis l'ADR 0110 — {@link GitRepositories}) est SCELLÉ à l'écriture du job (ADR 0015, clé du
 * locataire, données associées = le job) : la base, l'index de recherche, le fil d'activité et toute lecture du job
 * ({@code GET /jobs/{id}}, liste, run avec son job) ne portent que {@code enc:v1:…}, jamais le clair. L'ordonnanceur
 * l'ouvre au lancement et le remet au seul Secret du run ({@code GRAAL_GIT_PASSWORD}, ADR 0025).
 *
 * <p>Le job {@code database-migration} range encore le sien en clair (et le rend en lecture) : celui-ci fait mieux,
 * sans changer le contrat — une valeur relue et renvoyée telle quelle (PATCH, formulaire d'édition) reste scellée ;
 * une valeur scellée d'un AUTRE job (ou d'un autre locataire) ne s'ouvre pas sous ce job : 400 nommé.</p>
 */
final class SasGitPasswords {

    private SasGitPasswords() {
    }

    /** Scelle le mot de passe du dépôt du job (ou vérifie qu'une valeur déjà scellée est bien la sienne). */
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
                            "options.repository.password : valeur scellée d'un autre job, à ressaisir");
                }
                return;
            }
            repository.setPassword(store.seal(tenant, key, password));
        });
    }
}
