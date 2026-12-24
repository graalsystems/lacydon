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
 * The model of a {@code dlt} run (ADR 0110) for {@code dlt.run.sh.ftl} and the {@code git-clone} init
 * container of {@code job.yaml.ftl}. Computed by the SAME method in production ({@code
 * KubernetesJobSchedulerAdapter.preDlt}) and in tests ({@code TemplateModels}).
 *
 * <ul>
 *   <li>{@code gitUrl}, {@code gitRevision}, {@code gitUsername}: the repository (https URL without
 *   credentials, validated by
 *       {@code DltPrograms}); the password is NEVER in the model — {@code gitPassword} only says that it
 *       arrives through the run's Secret, in the init container alone;</li>
 *   <li>{@code gitImage}: the PLATFORM's image ({@code graal.runtime.images.dlt}), even if the job sets a
 *       {@code docker_image}: the container that holds the password is always graal's;</li>
 *   <li>{@code projectDir}, {@code pythonPath}, {@code module} or {@code file}, {@code arguments} (parameters
 *   of the
 *       options, then of the job, then of the run), {@code pipelineName}.</li>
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
