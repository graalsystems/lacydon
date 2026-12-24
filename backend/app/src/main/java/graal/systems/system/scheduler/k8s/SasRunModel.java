package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.FileLibrary;
import graal.systems.system.GitLibrary;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.SASOptions;
import graal.systems.system.SasPrograms;
import graal.systems.system.StandardErrorCodes;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The model of a {@code sas} run (ADR 0052) for {@code sas.run.sh.ftl}, {@code sas.run.sh.yaml.ftl} and
 * {@code job.yaml.ftl}: what {@code graal-sas run} receives. Computed by the SAME method in production
 * ({@code KubernetesJobSchedulerAdapter.preSAS}) and in tests ({@code TemplateModels}).
 *
 * <ul>
 *   <li>{@code inline}: the job carries lines, which go into the ConfigMap ({@code program.sas}, mounted
 *       read-only under {@code /etc/graal-sas}); without them, neither key nor mount;</li>
 *   <li>{@code program}: the project's main program, or {@code /etc/graal-sas/program.sas};
 *       {@code autoexec}: the lines run before it;</li>
 *   <li>{@code archive}: the NAME of the archive file, placed by {@code prepare-s3} in {@code /workspace};
 *       {@code git}: URL, revision, subfolder, repository user — the password, for its part, is never in
 *       the model: {@code gitPassword} only says that it arrives through the run's Secret;</li>
 *   <li>{@code publish}: {@code <output>/<job name>/<run id>}.</li>
 * </ul>
 * Each value is passed through {@code shq} in the template; those that start with a user value
 * are written {@code --option=value} (a value starting with {@code -…} is never read as an option).
 */
final class SasRunModel {

    static final String MODEL = "sasRun";
    static final String INLINE_PROGRAM = "/etc/graal-sas/program.sas";
    private static final Pattern NOT_SAFE = Pattern.compile("[^A-Za-z0-9._-]+");

    private SasRunModel() {
    }

    static Map<String, Object> model(Job job, JobRun run, List<ResolvedLibrary> libraries, boolean gitPassword) {
        SASOptions options = (SASOptions) job.getOptions();
        Map<String, Object> model = new LinkedHashMap<>();
        boolean inline = SasPrograms.hasLines(options);
        boolean project = StringUtils.isNotBlank(options.getProgram());
        model.put("inline", inline);
        model.put("program", project ? options.getProgram() : INLINE_PROGRAM);
        model.put("autoexec", inline && project);
        if (options.getArchive() != null) {
            model.put("archive", archiveName(options.getArchive(), libraries));
        }
        GitLibrary repository = options.getRepository();
        if (repository != null) {
            Map<String, Object> git = new LinkedHashMap<>();
            git.put("url", repository.getUrl());
            putIfNotBlank(git, "revision", repository.getRevision());
            putIfNotBlank(git, "path", repository.getPath());
            putIfNotBlank(git, "username", repository.getUsername());
            model.put("git", git);
        }
        model.put("gitPassword", gitPassword);
        if (StringUtils.isNotBlank(options.getOutput())) {
            model.put("publish", StringUtils.stripEnd(options.getOutput(), "/") + "/" + slug(job) + "/" + run.getId());
        }
        return model;
    }

    /**
     * The bucket the run reads and writes: that of {@code output} and of the {@code LIBNAME … S3} without keys of
     * the lines.
     * Only one per run (fixed variable names, like low-code and Hadoop); two, or a name that is not a bucket
     * name: 400 {@code LOWCODE_S3_BUCKET}, before any Kubernetes object.
     */
    static Optional<String> bucket(SASOptions options) {
        Set<String> buckets = new TreeSet<>();
        if (StringUtils.isNotBlank(options.getOutput())) {
            buckets.add(SasPrograms.outputBucket(options.getOutput()));
        }
        for (String name : SasPrograms.libnameS3Buckets(options)) {
            if (!name.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) {
                throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                        "s3://" + StringUtils.abbreviate(name, 70) + ": not a S3 bucket name (lower case, 3 to 63 characters)");
            }
            buckets.add(name);
        }
        if (buckets.size() > 1) {
            throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                    "A SAS run reads and writes a single S3 bucket in this version (output and LIBNAME S3), this one names " + buckets);
        }
        return buckets.stream().findFirst();
    }

    /** The job name without accents, reduced to {@code [A-Za-z0-9._-]} (80 at most); failing that, its ID. */
    static String slug(Job job) {
        String ascii = StringUtils.stripAccents(StringUtils.defaultString(job.getName()));
        String slug = StringUtils.strip(NOT_SAFE.matcher(ascii).replaceAll("-"), "-.");
        slug = StringUtils.left(slug, 80);
        return StringUtils.isBlank(slug) ? job.getId() : slug;
    }

    private static String archiveName(FileLibrary archive, List<ResolvedLibrary> libraries) {
        return (libraries == null ? List.<ResolvedLibrary>of() : libraries).stream()
                .filter(l -> archive.equals(l.getLibrary()) && StringUtils.isNotBlank(l.getName()))
                .map(ResolvedLibrary::getName)
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "options.archive: library " + StringUtils.abbreviate(archive.getKey(), 80) + " not found"));
    }

    private static void putIfNotBlank(Map<String, Object> model, String key, String value) {
        if (StringUtils.isNotBlank(value)) {
            model.put(key, value);
        }
    }
}
