package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Les règles d'un job {@code dbt} tiré de git (ADR 0118, {@code options.repository}), vérifiées à l'écriture (400
 * {@code INVALID_DEFINITION}) : dépôt aux règles de {@link GitRepositories} (son {@code path} est sans objet),
 * {@code project_dir} et {@code profile} RELATIFS au dépôt (ni {@code /} en tête, ni segment {@code ..}). Sans
 * dépôt, rien ne change (le chemin absolu de {@code project_dir} reste celui de l'image du client).
 */
public final class DbtGit {

    private DbtGit() {
    }

    public static void check(DbtOptions options) {
        GitLibrary repository = options.getRepository();
        if (repository == null) {
            return;
        }
        GitRepositories.check("options.repository", repository);
        if (!GitRepositories.isBlank(repository.getPath())) {
            throw GitRepositories.invalid("options.repository.path : sans objet pour un job dbt, le dossier du projet"
                    + " dans le dépôt est options.project_dir");
        }
        DbmatePrograms.checkPath("options.project_dir", options.getProjectDir());
        String profile = options.getProfile();
        // Le défaut historique /root/.dbt vaut « le dossier du projet » : pas de profil propre.
        if (!GitRepositories.isBlank(profile) && !profile.trim().startsWith("/root")) {
            DbmatePrograms.checkPath("options.profile", profile);
        }
    }
}
