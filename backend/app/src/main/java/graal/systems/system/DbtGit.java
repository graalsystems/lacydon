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
 * The rules of a {@code dbt} job pulled from git (ADR 0118, {@code options.repository}), checked on write (400
 * {@code INVALID_DEFINITION}): repository under the rules of {@link GitRepositories} (its {@code path} is moot),
 * {@code project_dir} and {@code profile} RELATIVE to the repository (no leading {@code /}, no {@code ..}
 * segment).
 * Without a repository, nothing changes (the absolute path of {@code project_dir} remains that of the
 * customer image).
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
            throw GitRepositories.invalid("options.repository.path: not applicable to a dbt job, the project folder"
                    + " in the repository is options.project_dir");
        }
        DbmatePrograms.checkPath("options.project_dir", options.getProjectDir());
        String profile = options.getProfile();
        // The historical default /root/.dbt means "the project folder": no profile of its own.
        if (!GitRepositories.isBlank(profile) && !profile.trim().startsWith("/root")) {
            DbmatePrograms.checkPath("options.profile", profile);
        }
    }
}
