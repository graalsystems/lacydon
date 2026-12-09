package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.TenantStorage;
import graal.systems.core.storage.sts.RunStorageScope;
import graal.systems.system.FileLibrary;
import graal.systems.system.Job;
import graal.systems.system.ResolvedLibrary;
import graal.systems.system.UntrustedClusters;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Ce que le run NOMME dans le stockage du locataire ([ADR 0101]), à la place des clés permanentes qui ouvraient tout :
 * <ul>
 *   <li><strong>bibliothèques fichier</strong> ({@code prepare-s3}) : chaque objet {@code <bucket des bibliothèques>/<clé>}
 *       en LECTURE, et lui seul (plus de {@code aws s3 ls} du bucket entier) ;</li>
 *   <li><strong>job hadoop sur un datalake S3</strong> ({@code fetch-job-xml}) : le préfixe de staging
 *       {@code tmp/hadoop-yarn/staging/<utilisateur>/.staging/<jobId>/} en LECTURE (liste comprise).</li>
 * </ul>
 * <p>Les deux ensemble font UNE portée, donc un seul appel STS. Vide : le run n'a pas besoin du stockage du
 * locataire. Hors de ces deux familles (clés d'un BUCKET nommé par un DAG low-code, un {@code s3a://}, une sortie
 * SAS) : inchangé, voir l'ADR (§ « Ce qui n'est pas couvert »).</p>
 */
final class RunStorageScopes {

    static final String HADOOP_STAGING = "tmp/hadoop-yarn/staging/%s/.staging/%s/";

    /** Utilisateur hadoop (nom POSIX de YARN), revue sécurité du 2026-11-01. */
    static final Pattern HADOOP_USER = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");
    /** Identifiant de job MapReduce ({@code job_<horodatage>_<rang>}), chiffres ASCII seulement. */
    static final Pattern HADOOP_JOB_ID = Pattern.compile("^job_[0-9]{1,20}_[0-9]{1,10}$");

    private RunStorageScopes() {
    }

    /** Vrai si le run recevrait une clé PERMANENTE du stockage du locataire (ce que STS remplace). Ne lève jamais. */
    static boolean needsTenantStorage(Tenant tenant, Job job, List<ResolvedLibrary> libraries) {
        Map<String, Object> m = tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
        boolean fileLibraries = libraries != null && "s3".equals(String.valueOf(m.get("libraries-blob-storage-type")))
                && libraries.stream().anyMatch(l -> l != null && l.getLibrary() instanceof FileLibrary);
        return fileLibraries || UntrustedClusters.hadoopDatalakeKeys(job, tenant);
    }

    static RunStorageScope of(Tenant tenant, Job job, List<ResolvedLibrary> libraries) {
        RunStorageScope scope = librariesScope(tenant, libraries);
        if (UntrustedClusters.hadoopDatalakeKeys(job, tenant)) {
            scope = scope.plus(datalakeScope(tenant, job));
        }
        return scope;
    }

    static RunStorageScope librariesScope(Tenant tenant, List<ResolvedLibrary> libraries) {
        Map<String, Object> m = tenant == null || tenant.getMetadata() == null ? Map.of() : tenant.getMetadata().any();
        List<RunStorageScope.Grant> grants = new ArrayList<>();
        if (libraries != null && "s3".equals(String.valueOf(m.get("libraries-blob-storage-type")))) {
            for (ResolvedLibrary l : libraries) {
                if (l.getLibrary() instanceof FileLibrary file) {
                    // La clé CONFIRMÉE par le stockage (métadonnées lues dans le bucket des bibliothèques du
                    // locataire à la résolution), jamais la chaîne du job ; et elle doit être celle que le job nomme
                    // (c'est elle que prepare-s3 téléchargera).
                    String key = l.getStorageKey();
                    if (key == null || !key.equals(file.getKey())) {
                        throw new IllegalArgumentException("a file library was not resolved by the library storage");
                    }
                    String bucket = TenantStorage.require(tenant.getMetadata(), "libraries-blob-storage-bucket");
                    grants.add(RunStorageScope.Grant.readObject(bucket, key));
                }
            }
        }
        return new RunStorageScope(grants.isEmpty() ? null : TenantStorage.endpoint(tenant.getMetadata(), "libraries"), grants);
    }

    /**
     * L'utilisateur de staging hadoop de CE job (ADR 0101, § portées) : {@code graal-} + 26 hexadécimaux de
     * SHA-256({@code locataire:job}), 32 caractères, forme {@link #HADOOP_USER}. Déterministe et propre au job :
     * le client Hadoop du job le déclare ({@code HADOOP_USER_NAME}, métadonnée {@code hadoop-user}).
     */
    static String stagingUser(Tenant tenant, Job job) {
        if (tenant == null || tenant.getId() == null || job == null || job.getId() == null || job.getId().isBlank()) {
            throw new IllegalArgumentException("the hadoop staging user needs a saved job of a tenant");
        }
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((tenant.getId() + ":" + job.getId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return "graal-" + java.util.HexFormat.of().formatHex(h).substring(0, 26);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static RunStorageScope datalakeScope(Tenant tenant, Job job) {
        String bucket = TenantStorage.require(tenant.getMetadata(), "datalake-blob-storage-bucket");
        Object declared = job.getMetadata() == null ? null : job.getMetadata().any().get("hadoop-user");
        String jobId = job.getOptions() instanceof graal.systems.system.HadoopOptions h ? h.getJobId() : null;
        // Revue du 2026-11-01 (3b) : l'utilisateur de staging est CALCULÉ par graal à partir du job, jamais pris de
        // l'auteur. Un auteur du même locataire ne peut donc pas nommer le répertoire d'un autre job. S'il déclare
        // un `hadoop-user`, ce doit être celui-là (sinon refus nommé, sans appel STS).
        String u = stagingUser(tenant, job);
        if (declared != null && !(declared instanceof String d && (d.isEmpty() || d.equals(u)))) {
            throw new IllegalArgumentException("hadoop-user must be the staging user graal derives for this job: " + u);
        }
        // L'identifiant de job reste celui du client Hadoop (graal ne l'émet pas) mais n'ouvre que SOUS le
        // répertoire de CE job : forme fermée, sinon refus nommé (jamais la valeur reçue).
        if (jobId == null || !HADOOP_JOB_ID.matcher(jobId).matches()) {
            throw new IllegalArgumentException("the hadoop job id must match " + HADOOP_JOB_ID.pattern());
        }
        String prefix = HADOOP_STAGING.formatted(u, jobId);
        return new RunStorageScope(TenantStorage.endpoint(tenant.getMetadata(), "datalake"),
                List.of(RunStorageScope.Grant.readPrefix(bucket, prefix)));
    }
}
