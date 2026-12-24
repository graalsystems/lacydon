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
 * What NEVER leaves for a cluster controlled by a tenant member (ADR 0025 "external cluster",
 * ADR 0027, security review of 2026-10-24): a device, or an untrusted infrastructure
 * ({@link Infrastructure#isTrusted()} false — its target was written by a tenant administrator).
 * The Secret and the ConfigMaps of a run are readable by them there.
 *
 * <p>Shared by the domain ({@code JobManager}, refusal BEFORE launch) and the scheduler (second
 * barrier, on what the launch actually resolves: S3 keys, cited secrets, registry, connection).</p>
 *
 * <p><strong>Amendment of ADR 0088 §4 (ADR 0114, lot K3, 2026-11-25)</strong>: a {@code cluster-secret}
 * Kerberos identity designates a Secret of the namespace of the run's infrastructure, which graal NEVER
 * reads (neither vault nor Kubernetes API): the kubelet mounts it into a platform container. Nothing LEAVES
 * graal: it goes to an untrusted infrastructure ({@link #keytabLeavesGraal}). A keytab from the vault, the
 * password of an account or the keytab of the managed KDC do leave graal: always refused.</p>
 */
public final class UntrustedClusters {

    private UntrustedClusters() {
    }

    /**
     * ADR 0114, lot K3: true if the Kerberos key of this connection (read for a run) LEAVES graal — vault
     * keytab, password, managed KDC, older connection; false for a {@code cluster-secret} identity, whose key
     * stays in a Secret of the customer's cluster. A non-kerberized connection: false.
     */
    public static boolean keytabLeavesGraal(DataConnection connection) {
        if (connection == null || !(connection.kerberos() || connection.managedKerberos() || connection.designatesKerberosIdentity())) {
            return false;
        }
        return connection.getKerberosProjection() == null || !connection.getKerberosProjection().clusterSecret();
    }

    /** True for a cluster controlled by the tenant: a device, or an untrusted infrastructure. */
    public static boolean isUntrusted(WithTargetAndMetadata target) {
        return target instanceof Device || (target instanceof Infrastructure infrastructure && !infrastructure.isTrusted());
    }

    /**
     * What a run carries with it that an UNtrusted cluster must not receive (control review of
     * 2026-10-01, item 3): the job identity (its client secret, the run Secret), the password of
     * the warehouse of a database migration (rendered into the run's ConfigMaps), the registry
     * credentials of a Docker job, the git password of a SAS project or a private dlt repository (ADR 0110).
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
     * Like {@link #carriesObjectStorageKeys(Job)}, with the tenant (counter-review of 2026-10-24, C): a
     * {@code hadoop} job whose tenant has an S3 datalake receives its {@code datalake-blob-storage-access-*}
     * keys (init container {@code fetch-job-xml}).
     */
    public static boolean carriesObjectStorageKeys(Job job, graal.systems.core.Tenant tenant) {
        return carriesObjectStorageKeys(job) || hadoopDatalakeKeys(job, tenant);
    }

    /** A hadoop job on an S3 datalake of the tenant: its keys go into the run Secret. */
    public static boolean hadoopDatalakeKeys(Job job, graal.systems.core.Tenant tenant) {
        return job.getOptions() instanceof HadoopOptions && tenant != null && tenant.getMetadata() != null
                && "s3".equalsIgnoreCase(String.valueOf(tenant.getMetadata().any().get("datalake-blob-storage-type")));
    }

    /** Would the run ask for the TENANT's object storage keys (all its buckets, with write access)? */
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
            // The project archive (prepare-s3); `output` and an S3 LIBNAME receive the keys of the project's bucket.
            libraries.add(sas.getArchive());
            if (StringUtils.isNotBlank(sas.getOutput()) || !SasPrograms.libnameS3Buckets(sas).isEmpty()) {
                return true;
            }
        }
        return libraries.stream().anyMatch(l -> l instanceof FileLibrary);
    }

    /**
     * The EXPLICIT refusal of a run to an untrusted infrastructure, rather than a silent omission:
     * {@code INFRASTRUCTURE_NOT_TRUSTED} which says what the job would ask for. Empty if nothing is withheld.
     */
    public static Optional<InternalException> infrastructureRunViolation(Infrastructure infrastructure, Job job) {
        return infrastructureRunViolation(infrastructure, job, null);
    }

    public static Optional<InternalException> infrastructureRunViolation(Infrastructure infrastructure, Job job, graal.systems.core.Tenant tenant) {
        return infrastructureRunViolation(infrastructure, job, tenant, false);
    }

    /**
     * @param scopedTenantStorage true when STS is armed with {@code graal.storage.sts.allow-untrusted}
     *                            (ADR 0101): file libraries and hadoop staging leave as TEMPORARY credentials
     *                            bounded to what the job names, read-only — these are no longer "the tenant's
     *                            keys". Still withheld are the keys of a BUCKET (low-code S3 source, output or
     *                            S3 LIBNAME of a SAS run).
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

    /** The keys of a named BUCKET (not the tenant's): STS does not replace them (ADR 0101, out of scope). */
    static boolean carriesBucketKeys(Job job) {
        if (job.getOptions() instanceof LowCodeOptions) {
            return true;
        }
        return job.getOptions() instanceof SASOptions sas
                && (StringUtils.isNotBlank(sas.getOutput()) || !SasPrograms.libnameS3Buckets(sas).isEmpty());
    }

    /** {@code INFRASTRUCTURE_NOT_TRUSTED} listing {@code withheld}, or empty. */
    public static Optional<InternalException> refusal(Infrastructure infrastructure, List<String> withheld) {
        if (withheld.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(StandardErrorCodes.INFRASTRUCTURE_NOT_TRUSTED.wrapAsException(infrastructure.getId(), String.join(", ", withheld)));
    }
}
