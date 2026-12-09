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
 * Le modèle d'un run {@code sas} (ADR 0052) pour {@code sas.run.sh.ftl}, {@code sas.run.sh.yaml.ftl} et
 * {@code job.yaml.ftl} : ce que {@code graal-sas run} reçoit. Calculé par la MÊME méthode en production
 * ({@code KubernetesJobSchedulerAdapter.preSAS}) et dans les tests ({@code TemplateModels}).
 *
 * <ul>
 *   <li>{@code inline} : le job porte des lignes, qui partent dans la ConfigMap ({@code program.sas}, monté en
 *       lecture seule sous {@code /etc/graal-sas}) ; sans elles, ni clé ni montage ;</li>
 *   <li>{@code program} : le programme principal du projet, ou {@code /etc/graal-sas/program.sas} ;
 *       {@code autoexec} : les lignes s'exécutent avant lui ;</li>
 *   <li>{@code archive} : le NOM du fichier de l'archive, déposé par {@code prepare-s3} dans {@code /workspace} ;
 *       {@code git} : URL, révision, sous-dossier, utilisateur du dépôt — le mot de passe, lui, n'est jamais dans
 *       le modèle : {@code gitPassword} dit seulement qu'il arrive par le Secret du run ;</li>
 *   <li>{@code publish} : {@code <output>/<nom du job>/<id du run>}.</li>
 * </ul>
 * Chaque valeur est passée par {@code shq} dans le gabarit ; celles qui commencent par une valeur de l'utilisateur
 * s'écrivent {@code --option=valeur} (une valeur en {@code -…} n'est jamais lue comme une option).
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
     * Le bucket que le run lit et écrit : celui de {@code output} et des {@code LIBNAME … S3} sans clés des lignes.
     * Un seul par run (noms de variables fixes, comme le low-code et Hadoop) ; deux, ou un nom qui n'est pas un nom
     * de bucket : 400 {@code LOWCODE_S3_BUCKET}, avant tout objet Kubernetes.
     */
    static Optional<String> bucket(SASOptions options) {
        Set<String> buckets = new TreeSet<>();
        if (StringUtils.isNotBlank(options.getOutput())) {
            buckets.add(SasPrograms.outputBucket(options.getOutput()));
        }
        for (String name : SasPrograms.libnameS3Buckets(options)) {
            if (!name.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) {
                throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                        "s3://" + StringUtils.abbreviate(name, 70) + " : not a S3 bucket name (lower case, 3 to 63 characters)");
            }
            buckets.add(name);
        }
        if (buckets.size() > 1) {
            throw StandardErrorCodes.LOWCODE_S3_BUCKET.wrapAsException(
                    "A SAS run reads and writes a single S3 bucket in this version (output and LIBNAME S3), this one names " + buckets);
        }
        return buckets.stream().findFirst();
    }

    /** Le nom du job sans accents, réduit à {@code [A-Za-z0-9._-]} (80 au plus) ; à défaut, son identifiant. */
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
                        "options.archive : la bibliothèque " + StringUtils.abbreviate(archive.getKey(), 80) + " est introuvable"));
    }

    private static void putIfNotBlank(Map<String, Object> model, String key, String value) {
        if (StringUtils.isNotBlank(value)) {
            model.put(key, value);
        }
    }
}
