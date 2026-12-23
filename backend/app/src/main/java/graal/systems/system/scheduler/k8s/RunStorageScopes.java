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
 * What the run NAMES in the tenant's storage ([ADR 0101]), instead of the permanent keys that opened everything:
 * <ul>
 *   <li><strong>file libraries</strong> ({@code prepare-s3}): each object {@code <libraries bucket>/<key>}
 *       for READ, and only it (no more {@code aws s3 ls} of the whole bucket);</li>
 *   <li><strong>hadoop job on an S3 datalake</strong> ({@code fetch-job-xml}): the staging prefix
 *       {@code tmp/hadoop-yarn/staging/<user>/.staging/<jobId>/} for READ (listing included).</li>
 * </ul>
 * <p>Both together make ONE scope, so a single STS call. Empty: the run does not need the tenant's
 * storage. Outside these two families (keys of a BUCKET named by a low-code DAG, an {@code s3a://}, a SAS
 * output): unchanged, see the ADR (§ "What is not covered").</p>
 */
final class RunStorageScopes {

    static final String HADOOP_STAGING = "tmp/hadoop-yarn/staging/%s/.staging/%s/";

    /** Hadoop user (YARN POSIX name), security review of 2026-11-01. */
    static final Pattern HADOOP_USER = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");
    /** MapReduce job ID ({@code job_<timestamp>_<rank>}), ASCII digits only. */
    static final Pattern HADOOP_JOB_ID = Pattern.compile("^job_[0-9]{1,20}_[0-9]{1,10}$");

    private RunStorageScopes() {
    }

    /** True if the run would receive a PERMANENT key of the tenant's storage (what STS replaces). Never throws. */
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
                    // The key CONFIRMED by storage (metadata read in the tenant's libraries bucket
                    // at resolution), never the job's string; and it must be the one the job names
                    // (it is the one prepare-s3 will download).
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
     * The hadoop staging user of THIS job (ADR 0101, § scopes): {@code graal-} + 26 hex digits of
     * SHA-256({@code tenant:job}), 32 characters, {@link #HADOOP_USER} form. Deterministic and specific to the job:
     * the job's Hadoop client declares it ({@code HADOOP_USER_NAME}, {@code hadoop-user} metadata).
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
        // Review of 2026-11-01 (3b): the staging user is COMPUTED by graal from the job, never taken from
        // the author. An author of the same tenant therefore cannot name another job's directory. If they declare
        // a `hadoop-user`, it must be that one (otherwise explicit refusal, without an STS call).
        String u = stagingUser(tenant, job);
        if (declared != null && !(declared instanceof String d && (d.isEmpty() || d.equals(u)))) {
            throw new IllegalArgumentException("hadoop-user must be the staging user graal derives for this job: " + u);
        }
        // The job ID remains that of the Hadoop client (graal does not issue it) but only opens UNDER the
        // directory of THIS job: closed form, otherwise explicit refusal (never the value received).
        if (jobId == null || !HADOOP_JOB_ID.matcher(jobId).matches()) {
            throw new IllegalArgumentException("the hadoop job id must match " + HADOOP_JOB_ID.pattern());
        }
        String prefix = HADOOP_STAGING.formatted(u, jobId);
        return new RunStorageScope(TenantStorage.endpoint(tenant.getMetadata(), "datalake"),
                List.of(RunStorageScope.Grant.readPrefix(bucket, prefix)));
    }
}
