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
 * Le modèle {@code gitClone} de l'init-container {@code git-clone} de {@code job.yaml.ftl} (ADR 0110, 0118) : commun
 * aux types qui tirent leur code d'un dépôt ({@code dlt}, {@code dbmate}, {@code dbt} en mode git). Le mot de passe
 * n'y est JAMAIS : {@code gitPassword} dit seulement qu'il arrive par le Secret du run. {@code gitImage} est l'image de
 * la PLATEFORME (dlt), quelle que soit l'image du job.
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
