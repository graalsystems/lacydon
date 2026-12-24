package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.GitLibrary;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The {@code gitClone} model of the {@code git-clone} init container of {@code job.yaml.ftl} (ADR 0110,
 * 0118): common to the types that pull their code from a repository ({@code dlt}, {@code dbmate}, {@code dbt}
 * in git mode). The password is NEVER in it: {@code gitPassword} only says that it arrives through the run's
 * Secret. {@code gitImage} is the PLATFORM's image (dlt), whatever the job's image.
 */
final class GitCloneModel {

    static final String MODEL = "gitClone";

    private GitCloneModel() {
    }

    static Map<String, Object> model(GitLibrary repository, boolean gitPassword, String gitImage) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("gitUrl", repository == null ? "" : StringUtils.trimToEmpty(repository.getUrl()));
        model.put("gitRevision", repository == null ? "" : StringUtils.trimToEmpty(repository.getRevision()));
        model.put("gitUsername", repository == null ? "" : StringUtils.trimToEmpty(repository.getUsername()));
        model.put("gitPassword", gitPassword);
        model.put("gitImage", gitImage);
        return model;
    }
}
