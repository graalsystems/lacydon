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
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.S3Error;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Efface les fichiers d'une table Iceberg SUPPRIMÉE, à la place de Polaris (ADR 0117, #446). BLOQUANT.
 *
 * <h2>Pourquoi pas Polaris</h2>
 * <p>Polaris 1.8.0 purge par une tâche qui lance UN fil virtuel par fichier
 * ({@code ManifestFileCleanupTaskHandler}, {@code Executors.newVirtualThreadPerTaskExecutor()}) contre l'UNIQUE pool
 * HTTP S3 du processus (Iceberg 1.11 partage le client Apache entre tous les {@code S3FileIO} de même configuration,
 * {@code HttpClientCache} ; 50 connexions par défaut). Au-delà de 50 suppressions en vol, un fil qui attend une
 * connexion s'endort DANS un {@code synchronized} d'httpcore 4.4.16 ({@code AbstractConnPool$2.get}) : sur le JDK 21
 * de l'image, il ÉPINGLE son porteur. Avec un CPU, les porteurs sont tous épinglés par des fils qui attendent, et
 * les 50 fils qui TIENNENT une connexion ne sont jamais reprogrammés : connexions jamais rendues, fermées par le
 * stockage, {@code CLOSE_WAIT}. Tout l'Iceberg de Polaris (commits de tous les locataires) attend le même pool : 500.
 * Mesuré le 2026-11-12 sur Polaris 1.8.0 {@code --cpus=1} (banc {@code dev/k3d/polaris/purge-isolee/}).</p>
 *
 * <h2>Ce que fait graal-api à la place</h2>
 * <ul>
 *   <li>un client S3 PROPRE à la purge ({@code UrlConnectionHttpClient} : aucun pool partagé, ni avec Polaris ni
 *       avec le reste de graal-api), fermé à la fin ;</li>
 *   <li>une requête à la fois : lecture des métadonnées et des manifestes, puis {@code DeleteObjects} par lots de
 *       {@link IcebergPurgeSettings#batchSize()} clés, débit plafonné à {@link IcebergPurgeSettings#objectsPerSecond()} ;</li>
 *   <li>l'ordre d'Iceberg ({@code CatalogUtil#dropTableData}) : fichiers de données (si {@code gc.enabled}), manifestes,
 *       listes de manifestes, métadonnées précédentes, statistiques, et le fichier de métadonnées COURANT en dernier
 *       — une reprise relit donc toujours ce qui reste ;</li>
 *   <li>rien hors de l'emplacement de la table : une clé d'un autre bucket, hors de {@code <table>/} ou à segment
 *       {@code .}/{@code ..} est COMPTÉE ({@code skipped}) et laissée. L'emplacement lui-même doit être strictement
 *       sous {@code [<préfixe>/]t_<locataire>/}. Avec le STS (production), les identifiants de la purge le disent
 *       aussi au stockage : lecture sous le préfixe du locataire, suppression sous celui de la table, rien d'autre.</li>
 * </ul>
 */
@Slf4j
public class IcebergTablePurger {

    /** Ouvre un client S3 borné : lecture sous {@code readPrefix}, suppression sous {@code deletePrefix}. */
    @FunctionalInterface
    public interface S3Access {
        Session open(String bucket, String readPrefix, String deletePrefix);
    }

    /** Le client d'UNE purge, et ce qu'il faut fermer avec lui (le client STS). */
    public record Session(S3Client s3, AutoCloseable onClose) implements AutoCloseable {
        @Override
        public void close() {
            try {
                this.s3.close();
                if (this.onClose != null) {
                    this.onClose.close();
                }
            } catch (Exception e) {
                log.debug("Purge Iceberg : fermeture du client ({})", e.toString());
            }
        }
    }

    /** Appelé après chaque lot : renouvelle le bail de la purge. */
    @FunctionalInterface
    public interface Progress {
        void deleted(long total);
    }

    /** Attente du plafond de débit (remplaçable par les tests). */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** Une purge qu'aucune reprise ne fera aboutir (emplacement hors du locataire, autre bucket) : terminale. */
    public static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    /** Objets supprimés, et laissés (hors de la table, ou refusés par le stockage). */
    public record Result(long deleted, long skipped) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final IcebergPurgeSettings settings;
    private final String bucket;
    private final String rootPrefix;
    private final S3Access access;
    private Sleeper sleeper = Thread::sleep;

    /**
     * @param bucket     le bucket du catalogue ({@code graal.iceberg.polaris.storage.bucket})
     * @param rootPrefix son préfixe de clés ({@code …storage.key-prefix}), vide s'il n'y en a pas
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

    /** Le préfixe de clés d'un locataire : {@code [<préfixe>/]t_<locataire>/}. */
    String tenantPrefix(String tenantId) {
        return this.rootPrefix + TenantSchemas.of(tenantId) + "/";
    }

    /** L'emplacement d'une table, vérifié : {@code [bucket, préfixe/]} strictement sous le locataire. Sinon {@link Refused}. */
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
     * Efface les fichiers de la table dont {@code metadataLocation} était le fichier de métadonnées courant au moment
     * du DROP. Un fichier de métadonnées absent = purge déjà faite (il est effacé en dernier) : 0 objet.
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
                log.info("Purge Iceberg : {} déjà absent, rien à effacer", metadataLocation);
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
                    // Liste effacée par une tentative précédente : ses manifestes (et leurs fichiers) l'ont été avant elle.
                    log.debug("Purge Iceberg : liste de manifestes {} absente", snapshot.manifestListLocation());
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
            // Manifeste effacé par une tentative précédente : ses fichiers l'ont été avant lui.
            log.debug("Purge Iceberg : manifeste {} absent", manifest.path());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Les suppressions, par lots, au débit plafonné ; les clés hors de la table sont comptées et laissées. */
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
            if (loc == null || !this.tableBucket.equals(loc[0]) || !loc[1].startsWith(this.tablePrefix) || dotSegment(loc[1])) {
                this.skipped++;
                this.skippedOutside++;
                return;
            }
            this.batch.add(loc[1]);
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
                log.warn("Purge Iceberg : {} objet(s) sous {} refusés par le stockage", refused, this.tablePrefix);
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
         * {@code DeleteObjects} ; -1 si le stockage refuse l'opération ENTIÈRE (403, ou tous les objets refusés) : un
         * RGW peut évaluer la suppression multiple contre l'ARN du BUCKET, que la politique de session (bornée à la
         * table) n'accorde pas. On passe alors, pour le reste de la purge, à une suppression par objet.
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
                log.info("Purge Iceberg : DeleteObjects refusé (403) sous {}, suppression objet par objet", this.tablePrefix);
                this.bulk = false;
                return -1;
            }
            long refused = 0;
            for (S3Error error : r.errors()) {
                // Un objet déjà absent n'est pas une erreur pour S3 ; un refus (AccessDenied) est laissé, compté.
                if (!"NoSuchKey".equals(error.code())) {
                    refused++;
                }
            }
            if (refused == ids.size() && r.errors().stream().allMatch(e -> "AccessDenied".equals(e.code()))) {
                log.info("Purge Iceberg : DeleteObjects refusé objet par objet sous {}, suppression unitaire", this.tablePrefix);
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
                    throw new IllegalStateException("purge interrompue", e);
                }
            }
        }

        @Override
        public void close() {
            if (this.skippedOutside > 0) {
                log.warn("Purge Iceberg : {} fichier(s) référencé(s) hors de s3://{}/{} laissé(s) en place", this.skippedOutside,
                        this.tableBucket, this.tablePrefix);
            }
        }
    }

    /** {@code s3://bucket/clé} (aussi {@code s3a://}, {@code s3n://}) → [bucket, clé] ; {@code null} sinon. */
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

    /** Une clé à segment {@code .} ou {@code ..}, ou à barres doublées : jamais touchée (politique du bucket, ADR 0087 §6). */
    static boolean dotSegment(String key) {
        String k = "/" + key;
        return k.contains("/../") || k.contains("/./") || k.endsWith("/..") || k.endsWith("/.") || k.contains("//");
    }

    // ── Accès S3 de la purge ───────────────────────────────────────────────────────────────────

    /**
     * L'accès de production : le compte RGW de Polaris (le seul qui ait la confiance du rôle STS du bucket), et,
     * avec un rôle, des identifiants d'{@code AssumeRole} dont la politique de SESSION ne permet que la lecture sous
     * le préfixe du locataire et la suppression sous celui de la table (renouvelés par le SDK). Sans rôle (boucle
     * locale), les clés du compte directement : la borne de graal-api ({@link Deleter#add}) reste la seule.
     */
    public static S3Access stsScoped(PolarisSettings.Storage storage) {
        return (bucket, readPrefix, deletePrefix) -> {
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
                String policy = sessionPolicy(bucket, readPrefix, deletePrefix);
                credentials = StsAssumeRoleCredentialsProvider.builder()
                        .stsClient(sts)
                        .refreshRequest(r -> r.roleArn(storage.stsRoleArn())
                                .roleSessionName(TenantS3Isolation.sessionName("purge-" + deletePrefix))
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
        };
    }

    /** Lecture sous le locataire, suppression sous la table : rien d'autre (ni écriture, ni liste, ni ACL). */
    static String sessionPolicy(String bucket, String readPrefix, String deletePrefix) {
        List<Object> st = new ArrayList<>();
        st.add(Map.of("Effect", "Allow", "Action", "s3:GetObject", "Resource", "arn:aws:s3:::" + bucket + "/" + readPrefix + "*"));
        st.add(Map.of("Effect", "Allow", "Action", "s3:DeleteObject", "Resource", "arn:aws:s3:::" + bucket + "/" + deletePrefix + "*"));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }
}
