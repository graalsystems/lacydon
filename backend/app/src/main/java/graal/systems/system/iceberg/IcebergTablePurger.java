package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.TenantSchemas;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.ContentFile;
import org.apache.iceberg.ManifestFile;
import org.apache.iceberg.ManifestFiles;
import org.apache.iceberg.ManifestReader;
import org.apache.iceberg.PartitionStatisticsFile;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.StatisticsFile;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TableMetadataParser;
import org.apache.iceberg.aws.s3.S3FileIO;
import org.apache.iceberg.exceptions.NotFoundException;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.util.PropertyUtil;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Erases the files of a DROPPED Iceberg table, in place of Polaris (ADR 0117, #446), and every file of a DELETED tenant
 * ({@link #purgeTenant}). BLOCKING.
 *
 * <h2>Why not Polaris</h2>
 * <p>Polaris 1.8.0 purges with a task that starts ONE virtual thread per file
 * ({@code ManifestFileCleanupTaskHandler}, {@code Executors.newVirtualThreadPerTaskExecutor()}) against the
 * SINGLE
 * S3 HTTP pool of the process (Iceberg 1.11 shares the Apache client between all {@code S3FileIO} instances
 * with the
 * same configuration, {@code HttpClientCache}; 50 connections by default). Beyond 50 deletes in flight, a thread
 * waiting for a connection goes to sleep INSIDE a {@code synchronized} of httpcore 4.4.16
 * ({@code AbstractConnPool$2.get}): on the image's JDK 21, it PINS its carrier. With one CPU, the carriers are
 * all
 * pinned by waiting threads, and the 50 threads that HOLD a connection are never rescheduled: connections never
 * returned, closed by the storage, {@code CLOSE_WAIT}. All of Polaris's Iceberg work (commits of every tenant)
 * waits
 * for the same pool: 500.
 * Measured on 2026-11-12 on Polaris 1.8.0 {@code --cpus=1} (test bench {@code
 * dev/k3d/polaris/purge-isolee/}).</p>
 *
 * <h2>What graal-api does instead</h2>
 * <ul>
 *   <li>an S3 client OF ITS OWN for the purge ({@code UrlConnectionHttpClient}: no shared pool, neither with
 *     Polaris
 *       nor with the rest of graal-api), closed at the end;</li>
 *   <li>one request at a time: reading the metadata and manifests, then {@code DeleteObjects} in batches of
 *       {@link IcebergPurgeSettings#batchSize()} keys, rate capped at {@link
 *       IcebergPurgeSettings#objectsPerSecond()};</li>
 *   <li>Iceberg's order ({@code CatalogUtil#dropTableData}): data files (if {@code gc.enabled}), manifests,
 *       manifest lists, previous metadata, statistics, and the CURRENT metadata file last
 *       — so a retry always re-reads what is left;</li>
 *   <li>nothing outside the table's location: a key from another bucket, outside {@code <table>/} or with a
 *       {@code .}/{@code ..} segment is COUNTED ({@code skipped}) and left. The location itself must be strictly
 *       under {@code [<prefix>/]t_<tenant>/}. With STS (production), the purge credentials tell the storage
 *       the same thing: read under the tenant's prefix, delete under the table's, nothing else.</li>
 * </ul>
 */
@Slf4j
public class IcebergTablePurger {

    /** Opens a bounded S3 client: read under {@code readPrefix}, delete under {@code deletePrefix}. */
    @FunctionalInterface
    public interface S3Access {
        Session open(String bucket, String readPrefix, String deletePrefix);

        /** The client of the purge of a whole tenant: lists and deletes under its prefix. */
        default Session openTenant(String bucket, String prefix) {
            return open(bucket, prefix, prefix);
        }
    }

    /** The client of ONE purge, and what must be closed with it (the STS client). */
    public record Session(S3Client s3, AutoCloseable onClose) implements AutoCloseable {
        @Override
        public void close() {
            try {
                this.s3.close();
                if (this.onClose != null) {
                    this.onClose.close();
                }
            } catch (Exception e) {
                log.debug("Iceberg purge: client close ({})", e.toString());
            }
        }
    }

    /** Called after each batch: renews the purge lease. */
    @FunctionalInterface
    public interface Progress {
        void deleted(long total);
    }

    /** Wait for the rate cap (replaceable by tests). */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** A purge that no retry will get through (location outside the tenant, another bucket): terminal. */
    public static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    /** Objects deleted, and left (outside the table, or refused by the storage). */
    public record Result(long deleted, long skipped) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final IcebergPurgeSettings settings;
    private final String bucket;
    private final String rootPrefix;
    private final S3Access access;
    private Sleeper sleeper = Thread::sleep;

    /**
     * @param bucket     the catalog bucket ({@code graal.iceberg.polaris.storage.bucket})
     * @param rootPrefix its key prefix ({@code …storage.key-prefix}), empty if there is none
     */
    public IcebergTablePurger(IcebergPurgeSettings settings, String bucket, String rootPrefix, S3Access access) {
        this.settings = settings;
        this.bucket = bucket;
        String p = StringUtils.strip(StringUtils.defaultString(rootPrefix), "/");
        this.rootPrefix = p.isEmpty() ? "" : p + "/";
        this.access = access;
    }

    IcebergTablePurger withSleeper(Sleeper s) {
        this.sleeper = s;
        return this;
    }

    /** A tenant's key prefix: {@code [<prefix>/]t_<tenant>/}. */
    String tenantPrefix(String tenantId) {
        return this.rootPrefix + TenantSchemas.of(tenantId) + "/";
    }

    /** Whether the storage holds at least one object of the tenant. */
    boolean hasFiles(String tenantId) {
        String prefix = wholeTenantPrefix(tenantId);
        try (Session session = this.access.openTenant(this.bucket, prefix)) {
            return !session.s3().listObjectsV2(ListObjectsV2Request.builder().bucket(this.bucket).prefix(prefix).maxKeys(1).build())
                    .contents().isEmpty();
        }
    }

    /**
     * Erases every file of a DELETED tenant: the objects under its prefix last modified before {@code before}, so that a
     * tenant created again with the same id loses nothing it wrote since. {@code location}, read from the queue, must be
     * exactly the prefix computed from the id, slash included; otherwise {@link Refused}.
     */
    public Result purgeTenant(String tenantId, String location, Instant before, Progress progress) {
        String prefix = wholeTenantPrefix(tenantId);
        String expected = "s3://" + this.bucket + "/" + prefix;
        if (!expected.equals(location)) {
            throw new Refused("location " + location + " is not the prefix of tenant " + tenantId + " (" + expected + ")");
        }
        try (Session session = this.access.openTenant(this.bucket, prefix);
             Deleter deleter = new Deleter(session.s3(), this.bucket, prefix, progress)) {
            long newer = 0;
            String token = null;
            do {
                ListObjectsV2Response page = session.s3().listObjectsV2(ListObjectsV2Request.builder().bucket(this.bucket)
                        .prefix(prefix).continuationToken(token).build());
                for (S3Object object : page.contents()) {
                    if (object.lastModified() == null || !object.lastModified().isBefore(before)) {
                        newer++;
                    } else {
                        deleter.addKey(object.key());
                    }
                }
                deleter.flush();
                // A page with nothing to delete still renews the lease.
                if (progress != null) {
                    progress.deleted(deleter.deleted);
                }
                token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
            } while (token != null);
            if (newer > 0) {
                log.info("Iceberg purge: {} object(s) under {} written after the deletion of tenant {} was asked, left", newer,
                        expected, tenantId);
            }
            return new Result(deleter.deleted, deleter.skipped + newer);
        }
    }

    /** {@link #tenantPrefix} of a real id: never an empty prefix, never the bucket. */
    private String wholeTenantPrefix(String tenantId) {
        if (StringUtils.isBlank(tenantId)) {
            throw new Refused("no tenant: nothing is listed nor deleted");
        }
        return tenantPrefix(tenantId);
    }

    /** A table's location, verified: {@code [bucket, prefix/]} strictly under the tenant. Otherwise {@link Refused}. */
    String[] tablePrefix(String tenantId, String tableLocation) {
        String[] loc = parse(tableLocation);
        if (loc == null || !this.bucket.equals(loc[0])) {
            throw new Refused("table location " + tableLocation + " is not in the catalog bucket " + this.bucket);
        }
        String key = StringUtils.appendIfMissing(loc[1], "/");
        String tenant = tenantPrefix(tenantId);
        if (!key.startsWith(tenant) || key.length() <= tenant.length() || dotSegment(key)) {
            throw new Refused("table location " + tableLocation + " is not strictly under s3://" + this.bucket + "/" + tenant);
        }
        return new String[]{loc[0], key};
    }

    /**
     * Erases the files of the table whose current metadata file was {@code metadataLocation} at the time of
     * the DROP. A missing metadata file = purge already done (it is erased last): 0 objects.
     */
    public Result purge(String tenantId, String metadataLocation, String tableLocation, Progress progress) {
        String[] table = tablePrefix(tenantId, tableLocation);
        String[] meta = parse(metadataLocation);
        if (meta == null || !table[0].equals(meta[0]) || !meta[1].startsWith(tenantPrefix(tenantId)) || dotSegment(meta[1])) {
            throw new Refused("metadata location " + metadataLocation + " is not under the tenant prefix");
        }
        try (Session session = this.access.open(table[0], tenantPrefix(tenantId), table[1]);
             Deleter deleter = new Deleter(session.s3(), table[0], table[1], progress)) {
            S3Client s3 = session.s3();
            FileIO io = new S3FileIO(() -> s3);
            TableMetadata metadata;
            try {
                metadata = TableMetadataParser.read(io, metadataLocation);
            } catch (NotFoundException e) {
                log.info("Iceberg purge: {} already missing, nothing to erase", metadataLocation);
                return new Result(0, 0);
            }
            Set<String> manifestLists = new LinkedHashSet<>();
            Map<String, ManifestFile> manifests = new LinkedHashMap<>();
            for (Snapshot snapshot : metadata.snapshots()) {
                if (snapshot.manifestListLocation() != null) {
                    manifestLists.add(snapshot.manifestListLocation());
                }
                try {
                    snapshot.allManifests(io).forEach(m -> manifests.putIfAbsent(m.path(), m));
                } catch (NotFoundException e) {
                    // List erased by a previous attempt: its manifests (and their files) were erased before it.
                    log.debug("Iceberg purge: manifest list {} missing", snapshot.manifestListLocation());
                }
            }
            if (PropertyUtil.propertyAsBoolean(metadata.properties(), "gc.enabled", true)) {
                for (ManifestFile manifest : manifests.values()) {
                    contentFiles(manifest, io, metadata, deleter);
                }
            }
            manifests.keySet().forEach(deleter::add);
            manifestLists.forEach(deleter::add);
            metadata.previousFiles().forEach(e -> deleter.add(e.file()));
            metadata.statisticsFiles().stream().map(StatisticsFile::path).forEach(deleter::add);
            metadata.partitionStatisticsFiles().stream().map(PartitionStatisticsFile::path).forEach(deleter::add);
            deleter.flush();
            deleter.add(metadataLocation);
            deleter.flush();
            return new Result(deleter.deleted, deleter.skipped);
        }
    }

    private static void contentFiles(ManifestFile manifest, FileIO io, TableMetadata metadata, Deleter deleter) {
        try (ManifestReader<? extends ContentFile<?>> reader = switch (manifest.content()) {
            case DATA -> ManifestFiles.read(manifest, io, metadata.specsById());
            case DELETES -> ManifestFiles.readDeleteManifest(manifest, io, metadata.specsById());
        }) {
            for (ContentFile<?> file : reader) {
                deleter.add(file.location());
            }
        } catch (NotFoundException e) {
            // Manifest erased by a previous attempt: its files were erased before it.
            log.debug("Iceberg purge: manifest {} missing", manifest.path());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The deletes, in batches, at the capped rate; keys outside the table are counted and left. */
    private final class Deleter implements AutoCloseable {
        private final S3Client s3;
        private final String tableBucket;
        private final String tablePrefix;
        private final Progress progress;
        private final LinkedHashSet<String> batch = new LinkedHashSet<>();
        long deleted;
        long skipped;
        private long skippedOutside;
        private boolean bulk = true;

        Deleter(S3Client s3, String tableBucket, String tablePrefix, Progress progress) {
            this.s3 = s3;
            this.tableBucket = tableBucket;
            this.tablePrefix = tablePrefix;
            this.progress = progress;
        }

        void add(String location) {
            String[] loc = parse(location);
            if (loc == null || !this.tableBucket.equals(loc[0])) {
                this.skipped++;
                this.skippedOutside++;
                return;
            }
            addKey(loc[1]);
        }

        /** A key as the storage lists it, taken as it is. */
        void addKey(String key) {
            if (!key.startsWith(this.tablePrefix) || dotSegment(key)) {
                this.skipped++;
                this.skippedOutside++;
                return;
            }
            this.batch.add(key);
            if (this.batch.size() >= IcebergTablePurger.this.settings.batchSize()) {
                flush();
            }
        }

        void flush() {
            if (this.batch.isEmpty()) {
                return;
            }
            long start = System.nanoTime();
            List<ObjectIdentifier> ids = new ArrayList<>(this.batch.size());
            this.batch.forEach(k -> ids.add(ObjectIdentifier.builder().key(k).build()));
            long refused = this.bulk ? deleteObjects(ids) : -1;
            if (refused < 0) {
                refused = deleteOneByOne(ids);
            }
            if (refused > 0) {
                log.warn("Iceberg purge: {} object(s) under {} refused by the storage", refused, this.tablePrefix);
            }
            this.deleted += ids.size() - refused;
            this.skipped += refused;
            this.batch.clear();
            if (this.progress != null) {
                this.progress.deleted(this.deleted);
            }
            pace(ids.size(), System.nanoTime() - start);
        }

        /**
         * {@code DeleteObjects}; -1 if the storage refuses the WHOLE operation (403, or every object refused): an
         * RGW may evaluate multi-delete against the ARN of the BUCKET, which the session policy (bounded to the
         * table) does not grant. The rest of the purge then moves to one delete per object.
         */
        private long deleteObjects(List<ObjectIdentifier> ids) {
            DeleteObjectsResponse r;
            try {
                r = this.s3.deleteObjects(b -> b.bucket(this.tableBucket)
                        .delete(Delete.builder().objects(ids).quiet(true).build()));
            } catch (S3Exception e) {
                if (e.statusCode() != 403) {
                    throw e;
                }
                log.info("Iceberg purge: DeleteObjects refused (403) under {}, deleting object by object", this.tablePrefix);
                this.bulk = false;
                return -1;
            }
            long refused = 0;
            for (S3Error error : r.errors()) {
                // An already missing object is not an error for S3; a refusal (AccessDenied) is left and counted.
                if (!"NoSuchKey".equals(error.code())) {
                    refused++;
                }
            }
            if (refused == ids.size() && r.errors().stream().allMatch(e -> "AccessDenied".equals(e.code()))) {
                log.info("Iceberg purge: DeleteObjects refused object by object under {}, deleting one at a time", this.tablePrefix);
                this.bulk = false;
                return -1;
            }
            return refused;
        }

        private long deleteOneByOne(List<ObjectIdentifier> ids) {
            long refused = 0;
            for (ObjectIdentifier id : ids) {
                try {
                    this.s3.deleteObject(b -> b.bucket(this.tableBucket).key(id.key()));
                } catch (S3Exception e) {
                    if (e.statusCode() == 403) {
                        refused++;
                    } else if (e.statusCode() != 404) {
                        throw e;
                    }
                }
            }
            return refused;
        }

        private void pace(int objects, long elapsedNanos) {
            long target = objects * 1000L / IcebergTablePurger.this.settings.objectsPerSecond();
            long wait = target - elapsedNanos / 1_000_000L;
            if (wait > 0) {
                try {
                    IcebergTablePurger.this.sleeper.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("purge interrupted", e);
                }
            }
        }

        @Override
        public void close() {
            if (this.skippedOutside > 0) {
                log.warn("Iceberg purge: {} file(s) outside s3://{}/{}, or with a . or .. segment, left in place", this.skippedOutside,
                        this.tableBucket, this.tablePrefix);
            }
        }
    }

    /** {@code s3://bucket/key} (also {@code s3a://}, {@code s3n://}) → [bucket, key]; {@code null} otherwise. */
    static String[] parse(String location) {
        if (location == null) {
            return null;
        }
        String l = location.trim();
        int sep = l.indexOf("://");
        if (sep < 0) {
            return null;
        }
        String scheme = l.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!Set.of("s3", "s3a", "s3n").contains(scheme)) {
            return null;
        }
        String rest = l.substring(sep + 3);
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) {
            return null;
        }
        return new String[]{rest.substring(0, slash), rest.substring(slash + 1)};
    }

    /** A key with a {@code .} or {@code ..} segment, or with doubled slashes: never touched (bucket policy, ADR 0087 §6). */
    static boolean dotSegment(String key) {
        String k = "/" + key;
        return k.contains("/../") || k.contains("/./") || k.endsWith("/..") || k.endsWith("/.") || k.contains("//");
    }

    // ── S3 access for the purge ────────────────────────────────────────────────────────────────

    /**
     * The production access: Polaris's RGW account (the only one trusted by the bucket's STS role), and,
     * with a role, {@code AssumeRole} credentials whose SESSION policy allows only reading under
     * the tenant's prefix and deleting under the table's (renewed by the SDK). Without a role (local
     * loop), the account keys directly: graal-api's bound ({@link Deleter#add}) remains the only one.
     */
    public static S3Access stsScoped(PolarisSettings.Storage storage) {
        return new S3Access() {
            @Override
            public Session open(String bucket, String readPrefix, String deletePrefix) {
                return session(storage, bucket, sessionPolicy(bucket, readPrefix, deletePrefix), "purge-" + deletePrefix);
            }

            @Override
            public Session openTenant(String bucket, String prefix) {
                return session(storage, bucket, tenantSessionPolicy(bucket, prefix), "purge-" + prefix);
            }
        };
    }

    private static Session session(PolarisSettings.Storage storage, String bucket, String policy, String name) {
        AwsCredentialsProvider account = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(storage.accessKey(), storage.secretKey()));
        Region region = Region.of(StringUtils.defaultIfBlank(storage.region(), "us-east-1"));
        AwsCredentialsProvider credentials = account;
        StsClient sts = null;
        if (StringUtils.isNotBlank(storage.stsRoleArn())) {
            sts = StsClient.builder()
                    .endpointOverride(URI.create(StringUtils.defaultIfBlank(storage.stsEndpoint(), storage.internalEndpoint())))
                    .region(region)
                    .credentialsProvider(account)
                    .httpClient(UrlConnectionHttpClient.create())
                    .build();
            credentials = StsAssumeRoleCredentialsProvider.builder()
                    .stsClient(sts)
                    .refreshRequest(r -> r.roleArn(storage.stsRoleArn())
                            .roleSessionName(TenantS3Isolation.sessionName(name))
                            .durationSeconds((int) Duration.ofHours(1).toSeconds())
                            .policy(policy))
                    .build();
        }
        S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(storage.internalEndpoint()))
                .region(region)
                .credentialsProvider(credentials)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).checksumValidationEnabled(false).build())
                .httpClient(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(60))
                        .build())
                .build();
        return new Session(s3, sts);
    }

    /** Read under the tenant, delete under the table: nothing else (no write, no list, no ACL). */
    static String sessionPolicy(String bucket, String readPrefix, String deletePrefix) {
        List<Object> st = new ArrayList<>();
        st.add(Map.of("Effect", "Allow", "Action", "s3:GetObject", "Resource", "arn:aws:s3:::" + bucket + "/" + readPrefix + "*"));
        st.add(Map.of("Effect", "Allow", "Action", "s3:DeleteObject", "Resource", "arn:aws:s3:::" + bucket + "/" + deletePrefix + "*"));
        return policy(st);
    }

    /** The purge of a whole tenant: list its prefix and delete under it: nothing else. */
    static String tenantSessionPolicy(String bucket, String prefix) {
        List<Object> st = new ArrayList<>();
        st.add(Map.of("Effect", "Allow", "Action", "s3:ListBucket", "Resource", "arn:aws:s3:::" + bucket,
                "Condition", Map.of("StringLike", Map.of("s3:prefix", prefix + "*"))));
        st.add(Map.of("Effect", "Allow", "Action", "s3:DeleteObject", "Resource", "arn:aws:s3:::" + bucket + "/" + prefix + "*"));
        return policy(st);
    }

    private static String policy(List<Object> st) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }
}
