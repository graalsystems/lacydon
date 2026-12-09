package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Ce qui ne part JAMAIS vers un cluster contrôlé par un membre du locataire (ADR 0025 « cluster externe »,
 * ADR 0027, revue sécurité du 2026-10-24) : un device, ou une infrastructure non fiable
 * ({@link Infrastructure#isTrusted()} faux — sa cible a été écrite par un administrateur de locataire).
 * Le Secret et les ConfigMaps d'un run y sont lisibles par lui.
 *
 * <p>Partagé par le domaine ({@code JobManager}, refus AVANT le lancement) et l'ordonnanceur (seconde
 * barrière, sur ce que le lancement résout réellement : clés S3, secrets cités, registre, connexion).</p>
 *
 * <p><strong>Amende de l'ADR 0088 §4 (ADR 0114, lot K3, 2026-11-25)</strong> : une identité Kerberos
 * {@code cluster-secret} désigne un Secret du namespace de l'infrastructure du run, que graal ne lit JAMAIS (ni
 * coffre, ni API Kubernetes) : le kubelet le monte dans un conteneur de la plateforme. Rien ne PART de graal : elle
 * passe vers une infrastructure non fiable ({@link #keytabLeavesGraal}). Une keytab du coffre, le mot de passe d'un
 * compte ou la keytab du KDC géré, elles, en partent : toujours refusées.</p>
 */
public final class UntrustedClusters {

    private UntrustedClusters() {
    }

    /**
     * ADR 0114, lot K3 : vrai si la clé Kerberos de cette connexion (lue pour un run) PART de graal — keytab du coffre, mot
     * de passe, KDC géré, connexion d'avant ; faux pour une identité {@code cluster-secret}, dont la clé reste dans un
     * Secret du cluster du client. Une connexion non kerbérisée : faux.
     */
    public static boolean keytabLeavesGraal(DataConnection connection) {
        if (connection == null || !(connection.kerberos() || connection.managedKerberos() || connection.designatesKerberosIdentity())) {
            return false;
        }
        return connection.getKerberosProjection() == null || !connection.getKerberosProjection().clusterSecret();
    }

    /** Vrai pour un cluster contrôlé par le locataire : un device, ou une infrastructure non fiable. */
    public static boolean isUntrusted(WithTargetAndMetadata target) {
        return target instanceof Device || (target instanceof Infrastructure infrastructure && !infrastructure.isTrusted());
    }

    /**
     * Ce qu'un run emporte et qu'un cluster NON fiable ne doit pas recevoir (revue de contrôle du
     * 2026-10-01, point 3) : l'identité du job (son secret client, Secret du run), le mot de passe de
     * l'entrepôt d'une migration de base (rendu dans les ConfigMaps du run), les identifiants de
     * registre d'un job Docker, le mot de passe git d'un projet SAS ou d'un dépôt dlt privé (ADR 0110).
     */
    public static boolean carriesSecretsForTrustedTargets(Job job) {
        return !secretsForTrustedTargets(job).isEmpty();
    }

    static List<String> secretsForTrustedTargets(Job job) {
        List<String> secrets = new ArrayList<>();
        if (StringUtils.isNotBlank(job.getIdentityId())) {
            secrets.add("the job identity");
        }
        if (job.getOptions() instanceof DatabaseMigrationOptions) {
            secrets.add("the database migration password");
        }
        if (job.getOptions() instanceof DockerOptions docker && StringUtils.isNotBlank(docker.getCredentials())) {
            secrets.add("the registry credentials");
        }
        if (GitRepositories.password(job.getOptions()).isPresent()) {
            secrets.add("the git password");
        }
        return secrets;
    }

    /**
     * Comme {@link #carriesObjectStorageKeys(Job)}, avec le locataire (contre-revue du 2026-10-24, C) : un job
     * {@code hadoop} dont le locataire a un datalake S3 reçoit ses clés {@code datalake-blob-storage-access-*}
     * (init-container {@code fetch-job-xml}).
     */
    public static boolean carriesObjectStorageKeys(Job job, graal.systems.core.Tenant tenant) {
        return carriesObjectStorageKeys(job) || hadoopDatalakeKeys(job, tenant);
    }

    /** Un job hadoop sur un datalake S3 du locataire : ses clés vont au Secret du run. */
    public static boolean hadoopDatalakeKeys(Job job, graal.systems.core.Tenant tenant) {
        return job.getOptions() instanceof HadoopOptions && tenant != null && tenant.getMetadata() != null
                && "s3".equalsIgnoreCase(String.valueOf(tenant.getMetadata().any().get("datalake-blob-storage-type")));
    }

    /** Le run demanderait-il les clés du stockage objet du LOCATAIRE (tous ses buckets, en écriture) ? */
    public static boolean carriesObjectStorageKeys(Job job) {
        if (job.getOptions() instanceof LowCodeOptions) {
            return true;
        }
        List<Library> libraries = new ArrayList<>(job.getLibraries() == null ? List.of() : job.getLibraries());
        if (job.getOptions() instanceof SparkOptions spark) {
            libraries.add(spark.getMainLibrary());
            if (spark.getPyFiles() != null) {
                libraries.addAll(spark.getPyFiles());
            }
        } else if (job.getOptions() instanceof FlinkOptions flink) {
            libraries.add(flink.getMainLibrary());
        } else if (job.getOptions() instanceof KnimeOptions knime) {
            libraries.add(knime.getArchive());
        } else if (job.getOptions() instanceof JvmOptions jvm) {
            libraries.add(jvm.getMainLibrary());
        } else if (job.getOptions() instanceof SASOptions sas) {
            // L'archive du projet (prepare-s3) ; `output` et un LIBNAME S3 reçoivent les clés du bucket du projet.
            libraries.add(sas.getArchive());
            if (StringUtils.isNotBlank(sas.getOutput()) || !SasPrograms.libnameS3Buckets(sas).isEmpty()) {
                return true;
            }
        }
        return libraries.stream().anyMatch(l -> l instanceof FileLibrary);
    }

    /**
     * Le refus NOMMÉ d'un run vers une infrastructure non fiable, plutôt qu'une omission silencieuse :
     * {@code INFRASTRUCTURE_NOT_TRUSTED} qui dit ce que le job demanderait. Vide si rien n'est retenu.
     */
    public static Optional<InternalException> infrastructureRunViolation(Infrastructure infrastructure, Job job) {
        return infrastructureRunViolation(infrastructure, job, null);
    }

    public static Optional<InternalException> infrastructureRunViolation(Infrastructure infrastructure, Job job, graal.systems.core.Tenant tenant) {
        return infrastructureRunViolation(infrastructure, job, tenant, false);
    }

    /**
     * @param scopedTenantStorage vrai quand STS est armé avec {@code graal.storage.sts.allow-untrusted} (ADR 0101) : les
     *                            bibliothèques fichier et le staging hadoop partent en identifiants TEMPORAIRES bornés à
     *                            ce que le job nomme, en lecture — ce n'est plus « les clés du locataire ». Restent
     *                            retenues les clés d'un BUCKET (source S3 low-code, sortie ou LIBNAME S3 d'un run SAS).
     */
    public static Optional<InternalException> infrastructureRunViolation(Infrastructure infrastructure, Job job, graal.systems.core.Tenant tenant,
                                                                         boolean scopedTenantStorage) {
        if (infrastructure.isTrusted()) {
            return Optional.empty();
        }
        List<String> withheld = new ArrayList<>(secretsForTrustedTargets(job));
        if (scopedTenantStorage ? carriesBucketKeys(job) : carriesObjectStorageKeys(job, tenant)) {
            withheld.add(scopedTenantStorage
                    ? "the keys of a bucket (low-code S3, SAS outputs)"
                    : "the object storage keys of the tenant (file libraries, low-code S3, SAS outputs, hadoop datalake)");
        }
        return refusal(infrastructure, withheld);
    }

    /** Les clés d'un BUCKET nommé (pas celles du locataire) : STS ne les remplace pas (ADR 0101, hors périmètre). */
    static boolean carriesBucketKeys(Job job) {
        if (job.getOptions() instanceof LowCodeOptions) {
            return true;
        }
        return job.getOptions() instanceof SASOptions sas
                && (StringUtils.isNotBlank(sas.getOutput()) || !SasPrograms.libnameS3Buckets(sas).isEmpty());
    }

    /** {@code INFRASTRUCTURE_NOT_TRUSTED} qui liste {@code withheld}, ou vide. */
    public static Optional<InternalException> refusal(Infrastructure infrastructure, List<String> withheld) {
        if (withheld.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(infrastructure.getId(), String.join(", ", withheld)));
    }
}
