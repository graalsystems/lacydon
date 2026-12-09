package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DltOptions;
import graal.systems.system.GitLibrary;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le modèle d'un run {@code dlt} (ADR 0110) pour {@code dlt.run.sh.ftl} et l'init-container {@code git-clone} de
 * {@code job.yaml.ftl}. Calculé par la MÊME méthode en production ({@code KubernetesJobSchedulerAdapter.preDlt}) et dans
 * les tests ({@code TemplateModels}).
 *
 * <ul>
 *   <li>{@code gitUrl}, {@code gitRevision}, {@code gitUsername} : le dépôt (URL https sans identifiant, validée par
 *       {@code DltPrograms}) ; le mot de passe n'est JAMAIS dans le modèle — {@code gitPassword} dit seulement qu'il
 *       arrive par le Secret du run, dans le seul init-container ;</li>
 *   <li>{@code gitImage} : l'image de la PLATEFORME ({@code graal.runtime.images.dlt}), même si le job pose un
 *       {@code docker_image} : le conteneur qui tient le mot de passe est toujours celui de graal ;</li>
 *   <li>{@code projectDir}, {@code pythonPath}, {@code module} ou {@code file}, {@code arguments} (paramètres des
 *       options, puis du job, puis du run), {@code pipelineName}.</li>
 * </ul>
 */
final class DltRunModel {

    static final String MODEL = "dltRun";

    private DltRunModel() {
    }

    static Map<String, Object> model(Job job, JobRun run, boolean gitPassword, String gitImage) {
        DltOptions options = (DltOptions) job.getOptions();
        Map<String, Object> model = new LinkedHashMap<>();
        GitLibrary repository = options.getRepository();
        model.put("gitUrl", repository == null ? "" : StringUtils.trimToEmpty(repository.getUrl()));
        model.put("gitRevision", repository == null ? "" : StringUtils.trimToEmpty(repository.getRevision()));
        model.put("gitUsername", repository == null ? "" : StringUtils.trimToEmpty(repository.getUsername()));
        model.put("gitPassword", gitPassword);
        model.put("gitImage", gitImage);
        model.put("projectDir", StringUtils.trimToEmpty(options.getProjectDir()));
        model.put("pythonPath", StringUtils.trimToEmpty(options.getPythonPath()));
        model.put("module", StringUtils.trimToEmpty(options.getModule()));
        model.put("file", StringUtils.trimToEmpty(options.getFile()));
        model.put("pipelineName", StringUtils.trimToEmpty(options.getPipelineName()));
        List<String> arguments = new ArrayList<>();
        if (options.getParameters() != null) {
            arguments.addAll(options.getParameters());
        }
        if (job.getParameters() != null) {
            arguments.addAll(job.getParameters());
        }
        if (run != null && run.getParameters() != null) {
            arguments.addAll(run.getParameters());
        }
        model.put("arguments", arguments);
        return model;
    }
}
