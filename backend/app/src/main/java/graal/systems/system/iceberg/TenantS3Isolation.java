package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L'isolation S3 par locataire de la façade Iceberg (ADR 0029 §5, ADR 0021 D-O9), mesurée sur un vrai
 * RGW Ceph 19.2 le 2026-10-02 : RGW ACCEPTE les en-têtes {@code x-amz-*} non signés qu'un run ajoute à
 * une requête signée par la façade. Signée avec la clé de l'entrepôt entier, une requête
 * {@code PUT …/t_a/x} + {@code x-amz-copy-source: …/t_b/secret} copiait les données d'un autre
 * locataire ; {@code x-amz-acl: public-read} rendait un objet public.
 *
 * <p>Deux protections, parce qu'aucune ne suffit seule (mesuré) :</p>
 * <ol>
 *   <li><strong>Identifiants STS par locataire</strong> : chaque signature est faite avec des
 *       identifiants temporaires d'{@code AssumeRole} dont la <em>politique de session</em> borne
 *       tout au préfixe {@code t_<locataire>/}. Une copie depuis un autre préfixe (PUT ou
 *       UploadPartCopy) exige de LIRE la source : refusée (403). Lecture, écriture, suppression et
 *       liste hors préfixe aussi.</li>
 *   <li><strong>Politique du bucket</strong> : RGW ne refuse pas, sous STS, un {@code x-amz-acl} ou un
 *       {@code x-amz-grant-*} non signé sur le préfixe du locataire. Des {@code Deny} sur ces clés de
 *       condition les ferment. Formes vérifiées sur RGW : {@code StringLike "*"} et la liste des ACL
 *       prédéfinies non privées — {@code Null: false} et {@code StringNotEquals "private"} refusent
 *       AUSSI les PUT normales.</li>
 * </ol>
 */
@Slf4j
public class TenantS3Isolation {

    /** Identifiants temporaires d'un locataire. */
    public record TenantCredentials(String accessKey, String secretKey, String sessionToken, Instant expiration) {
    }

    static final Duration SESSION = Duration.ofHours(1);
    static final Duration RENEW_BEFORE = Duration.ofMinutes(5);
    static final Duration POLICY_RECHECK = Duration.ofHours(1);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final IcebergSettings settings;
    private final String roleArn;
    private final String bucket;
    private final Map<String, TenantCredentials> cache = new ConcurrentHashMap<>();
    private volatile Instant policyEnsuredAt;
    private volatile StsClient sts;
    private volatile S3Client s3;

    public TenantS3Isolation(IcebergSettings settings, String roleArn, String bucket) {
        this.settings = settings;
        this.roleArn = roleArn;
        this.bucket = bucket;
    }

    public boolean configured() {
        return this.roleArn != null && !this.roleArn.isBlank();
    }

    /**
     * Les identifiants du locataire dont le préfixe de clés est {@code keyPrefix}
     * ({@code [<préfixe de l'entrepôt>/]t_<locataire>/}), en cache jusqu'à 5 minutes avant expiration.
     * BLOQUANT : appelé sur un fil élastique (la signature l'est déjà).
     */
    public TenantCredentials credentials(String keyPrefix) {
        ensureBucketPolicy();
        TenantCredentials c = this.cache.get(keyPrefix);
        if (c != null && Instant.now().isBefore(c.expiration().minus(RENEW_BEFORE))) {
            return c;
        }
        AssumeRoleResponse r = sts().assumeRole(b -> b
                .roleArn(this.roleArn)
                .roleSessionName(sessionName(keyPrefix))
                .durationSeconds((int) SESSION.toSeconds())
                .policy(sessionPolicy(this.bucket, keyPrefix)));
        c = new TenantCredentials(r.credentials().accessKeyId(), r.credentials().secretAccessKey(),
                r.credentials().sessionToken(), r.credentials().expiration());
        this.cache.put(keyPrefix, c);
        return c;
    }

    /** La politique du bucket posée (et revérifiée toutes les heures) avant toute signature. */
    void ensureBucketPolicy() {
        Instant at = this.policyEnsuredAt;
        if (at != null && Instant.now().isBefore(at.plus(POLICY_RECHECK))) {
            return;
        }
        synchronized (this) {
            if (this.policyEnsuredAt != null && Instant.now().isBefore(this.policyEnsuredAt.plus(POLICY_RECHECK))) {
                return;
            }
            s3().putBucketPolicy(b -> b.bucket(this.bucket).policy(bucketPolicy(this.bucket)));
            this.policyEnsuredAt = Instant.now();
            log.info("Façade Iceberg : politique du bucket {} posée (copie, ACL et grants refusés)", this.bucket);
        }
    }

    /** {@code [\w+=,.@-]}, 2 à 64 caractères (contrainte d'AssumeRole). */
    static String sessionName(String keyPrefix) {
        String s = ("graal-" + keyPrefix).replaceAll("[^\\w+=,.@-]", "-");
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    /**
     * La politique de SESSION : tout sous le préfixe, la liste bornée au préfixe, et
     * {@code s3:PutObject} sur l'ARN du bucket — RGW 19.2 évalue {@code CreateMultipartUpload} sur le
     * bucket (mesuré : sans cette ligne, l'écriture multipart est refusée ; avec, une initialisation
     * vers un autre préfixe passe mais ses parties et sa complétion sont refusées, et la garde de la
     * façade ne signe de toute façon que sous le préfixe).
     */
    static String sessionPolicy(String bucket, String keyPrefix) {
        List<Object> st = new ArrayList<>();
        st.add(Map.of("Effect", "Allow", "Action", "s3:*", "Resource", "arn:aws:s3:::" + bucket + "/" + keyPrefix + "*"));
        st.add(Map.of("Effect", "Allow", "Action", "s3:ListBucket", "Resource", "arn:aws:s3:::" + bucket,
                "Condition", Map.of("StringLike", Map.of("s3:prefix", keyPrefix + "*"))));
        st.add(Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", "arn:aws:s3:::" + bucket));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }

    /**
     * La politique du BUCKET : refus des copies, des ACL non privées, des grants et des ACL d'objet, et de
     * de toute écriture, lecture ou suppression d'une clé à segment {@code ..} ou {@code .} (ADR 0087, mesure 7 :
     * Polaris accepte une table à {@code t_a/../t_b/x} ; le RGW traite la clé littéralement, sans effet sur B —
     * on rend ces clés inutilisables, défense en double, y compris pour la purge au DROP qui suit les manifestes).
     */
    static String bucketPolicy(String bucket) {
        String objects = "arn:aws:s3:::" + bucket + "/*";
        List<Object> st = new ArrayList<>();
        st.add(deny("GraalDenyCopy", "s3:PutObject", objects, Map.of("StringLike", Map.of("s3:x-amz-copy-source", "*"))));
        st.add(deny("GraalDenyCannedAcl", "s3:PutObject", objects, Map.of("StringLike", Map.of("s3:x-amz-acl",
                List.of("public-*", "authenticated-read", "aws-exec-read", "bucket-owner-*", "log-delivery-write")))));
        for (String grant : List.of("read", "write", "read-acp", "write-acp", "full-control")) {
            // Une déclaration PAR clé : plusieurs clés dans une même condition se combinent en ET.
            st.add(deny("GraalDenyGrant" + grant.replace("-", ""), "s3:PutObject", objects,
                    Map.of("StringLike", Map.of("s3:x-amz-grant-" + grant, "*"))));
        }
        st.add(deny("GraalDenyObjectAcl", List.of("s3:PutObjectAcl", "s3:PutObjectVersionAcl"), objects, null));
        String b = "arn:aws:s3:::" + bucket + "/";
        st.add(deny("GraalDenyDotSegments", List.of("s3:PutObject", "s3:GetObject", "s3:DeleteObject"), List.of(b + "*/../*", b + "../*", b + "*/./*", b + "./*"), null));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("Version", "2012-10-17");
        p.put("Statement", st);
        return JSON.writeValueAsString(p);
    }

    private static Map<String, Object> deny(String sid, Object action, Object resource, Map<String, Object> condition) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("Sid", sid);
        d.put("Effect", "Deny");
        d.put("Principal", "*");
        d.put("Action", action);
        d.put("Resource", resource);
        if (condition != null) {
            d.put("Condition", condition);
        }
        return d;
    }

    private StsClient sts() {
        if (this.sts == null) {
            this.sts = StsClient.builder()
                    .endpointOverride(URI.create(this.settings.s3Endpoint()))
                    .region(Region.of(this.settings.s3Region()))
                    .credentialsProvider(warehouseCredentials())
                    .httpClient(UrlConnectionHttpClient.create())
                    .build();
        }
        return this.sts;
    }

    private S3Client s3() {
        if (this.s3 == null) {
            this.s3 = S3Client.builder()
                    .endpointOverride(URI.create(this.settings.s3Endpoint()))
                    .region(Region.of(this.settings.s3Region()))
                    .credentialsProvider(warehouseCredentials())
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .httpClient(UrlConnectionHttpClient.create())
                    .build();
        }
        return this.s3;
    }

    private StaticCredentialsProvider warehouseCredentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create(this.settings.s3AccessKey(), this.settings.s3SecretKey()));
    }
}
