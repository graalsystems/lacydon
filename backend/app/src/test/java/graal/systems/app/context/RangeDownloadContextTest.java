package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.CountingMinio;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Range: bytes=…} sur le téléchargement d'un objet de bucket ({@code downloadFile}) et d'une bibliothèque
 * ({@code downloadLibrary}), dans le VRAI {@code graal-api}, contre un VRAI MinIO derrière un relais qui compte
 * les octets sortis du stockage (2026-10-30, aperçu des gros Parquet de la console). Prouve : 206 +
 * {@code Content-Range} + {@code Accept-Ranges} ; 416 + {@code bytes *}{@code /taille} ; sans {@code Range}, la
 * réponse d'avant ; mêmes droits (sans {@code /bucket/read}, ni objet ni plage) ; et que seule la plage sort de S3.
 *
 * <p>Locataire jetable {@value #TENANT} (son stockage de bibliothèques est ce MinIO) : le locataire A du harnais
 * doit rester SANS stockage ({@link TenantStorageNotConfiguredContextTest}).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class RangeDownloadContextTest extends FullContextTest {

    static final String TENANT = "rg-locataire";
    static final String REALM = "rg-realm";
    static final String BUCKET = "rg-donnees";
    static final String LIBRARIES = "rg-bibliotheques";
    static final String DATALAKE = "rg-lac";
    static final int SIZE = 6 * 1024 * 1024;
    static final long HEADERS = 4 * 1024;
    static final MediaType BUCKET_MEDIA = MediaType.parseMediaType("application/vnd.graal.systems.v1.bucket+json");
    static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\"");

    static CountingMinio s3;
    static byte[] content;
    static String libraryId;
    static String bucketId;

    /** Après le démarrage du contexte (migrations jouées), une fois pour la classe. */
    @BeforeEach
    void seed() {
        if (s3 != null) {
            return;
        }
        s3 = CountingMinio.start();
        s3.createBucket(BUCKET);
        s3.createBucket(LIBRARIES);
        s3.createBucket(DATALAKE);
        content = new byte[SIZE];
        new Random(7).nextBytes(content);
        s3.put(BUCKET, "raw/gros.parquet", content, "application/octet-stream", "gros.parquet");
        libraryId = UUID.randomUUID().toString();
        s3.put(LIBRARIES, libraryId, content, "application/octet-stream", "outils.parquet");
        s3.put(DATALAKE, "exports/gros.parquet", content, "application/octet-stream", "gros.parquet");

        String metadata = "{"
                + "\"libraries-blob-storage-type\":\"s3\","
                + "\"libraries-blob-storage-bucket\":\"" + LIBRARIES + "\","
                + "\"libraries-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                + "\"libraries-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\","
                + "\"libraries-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                + "\"libraries-blob-storage-endpoint\":\"" + s3.endpoint() + "\","
                + "\"libraries-blob-storage-path-style-access\":\"true\","
                // 2026-10-31 : le lac du locataire (/data?download), sur le même MinIO compteur.
                + "\"datalake-blob-storage-type\":\"s3\","
                + "\"datalake-blob-storage-bucket\":\"" + DATALAKE + "\","
                + "\"datalake-blob-storage-access-id\":\"" + CountingMinio.ACCESS_KEY + "\","
                + "\"datalake-blob-storage-access-secret\":\"" + CountingMinio.SECRET_KEY + "\","
                + "\"datalake-blob-storage-region\":\"" + CountingMinio.REGION + "\","
                + "\"datalake-blob-storage-endpoint\":\"" + s3.endpoint() + "\","
                + "\"datalake-blob-storage-path-style-access\":\"true\"}";
        FullContext.sql(
                "insert into s_tenant.tenant(id, type, name, realm, sku, email, description, metadata, created, updated) values "
                        + "('" + TENANT + "', 'standard', 'Locataire Range', '" + REALM + "', 'free', 'rg@graal.test', 'Range', '"
                        + metadata + "', now(), now()) on conflict do nothing",
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('rg-user-admin', '" + TENANT + "', 'sub-rg-admin', 'rg-admin', '***************', 'rg-admin@graal.test', false, now(), now()), "
                        // Sans aucune affectation : ne lit pas le bucket.
                        + "('rg-user-nobody', '" + TENANT + "', 'sub-rg-nobody', 'rg-nobody', '***************', 'rg-nobody@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('rg-ra-admin', '" + TENANT + "', '0000-0000-0000-0001', 'rg-user-admin', 'user', '" + TENANT + "', 'tenant', now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.quota(id, tenant_id, key, level, scope, name, description, sku, \"limit\") values "
                        + "('rg-buckets', '" + TENANT + "', 'buckets.max', 'tenant', 'tenant', 'Buckets', 'rg', null, 100000) on conflict do nothing");
    }

    @AfterAll
    static void stop() {
        if (s3 != null) {
            s3.close();
        }
    }

    private static String admin() {
        return "Bearer " + FullContext.userToken(REALM, "sub-rg-admin");
    }

    /** Le bucket S3 « externe » déclaré par l'API (ses clés deviennent deux secrets du locataire). */
    private String bucket() {
        if (bucketId != null) {
            return bucketId;
        }
        EntityExchangeResult<String> created = this.client.post().uri("/api/v1/buckets").accept(BUCKET_MEDIA).contentType(BUCKET_MEDIA)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .bodyValue("{\"name\":\"rg-donnees\",\"uri\":{\"type\":\"s3\",\"path\":\"s3://" + BUCKET + "\",\"endpoint\":\""
                        + s3.endpoint() + "\",\"region\":\"" + CountingMinio.REGION + "\",\"access_key\":\"" + CountingMinio.ACCESS_KEY
                        + "\",\"secret_key\":\"" + CountingMinio.SECRET_KEY + "\"}}")
                .exchange().expectBody(String.class).returnResult();
        assertThat(created.getStatus().value()).as(created.getResponseBody()).isEqualTo(201);
        Matcher id = ID.matcher(created.getResponseBody());
        assertThat(id.find()).isTrue();
        bucketId = id.group(1);
        return bucketId;
    }

    /** L'objet ENTIER (6 Mio) dépasse les 256 Kio que le client de test met en mémoire par défaut. */
    private org.springframework.test.web.reactive.server.WebTestClient large() {
        return this.client.mutate().codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024)).build();
    }

    private EntityExchangeResult<byte[]> object(String authorization, String range) {
        s3.reset();
        return large().get().uri("/api/v1/buckets/" + bucket() + "/data?download&path=raw/gros.parquet")
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", authorization)
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    private EntityExchangeResult<byte[]> library(String range) {
        s3.reset();
        return large().get().uri("/api/v1/libraries/" + libraryId)
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    @Test
    @DisplayName("objet d'un bucket, bytes=-65536 : 206, Content-Range, et ~64 Kio seulement sortis de S3 (objet de 6 Mio)")
    void aBucketObjectTail() {
        EntityExchangeResult<byte[]> r = object(admin(), "bytes=-65536");

        assertThat(r.getStatus().value()).isEqualTo(206);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 65536) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(r.getResponseHeaders().getContentLength()).isEqualTo(65536);
        assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("raw/gros.parquet");
        assertThat(r.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 65536, SIZE));
        assertThat(s3.bytesFromStorage()).as("octets sortis de S3").isGreaterThanOrEqualTo(65536).isLessThan(65536 + HEADERS);
    }

    @Test
    @DisplayName("objet d'un bucket, bytes=a-b puis hors de l'objet : 206 exact, puis 416 « bytes */taille »")
    void aBucketObjectMiddleAndBeyond() {
        EntityExchangeResult<byte[]> middle = object(admin(), "bytes=4-1027");
        assertThat(middle.getStatus().value()).isEqualTo(206);
        assertThat(middle.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-1027/" + SIZE);
        assertThat(middle.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, 4, 1028));
        assertThat(s3.bytesFromStorage()).isLessThan(1024 + HEADERS);

        EntityExchangeResult<byte[]> beyond = object(admin(), "bytes=" + SIZE + "-");
        assertThat(beyond.getStatus().value()).isEqualTo(416);
        assertThat(beyond.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);
        assertThat(beyond.getResponseBody()).isNullOrEmpty();
    }

    @Test
    @DisplayName("sans Range, ou une plage à ignorer : 200, l'objet entier, comme avant (+ Accept-Ranges: bytes)")
    void withoutRangeNothingChanges() {
        for (String range : new String[]{null, "bytes=0-1,4-5", "items=0-9"}) {
            EntityExchangeResult<byte[]> r = object(admin(), range);
            assertThat(r.getStatus().value()).as(String.valueOf(range)).isEqualTo(200);
            assertThat(r.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isNull();
            assertThat(r.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
            assertThat(r.getResponseHeaders().getContentLength()).isEqualTo(SIZE);
            assertThat(r.getResponseBody()).isEqualTo(content);
        }
    }

    @Test
    @DisplayName("mêmes droits : sans /bucket/read, une plage n'ouvre rien, et rien ne sort de S3")
    void aRangeOpensNothing() {
        bucket();
        EntityExchangeResult<byte[]> r = object("Bearer " + FullContext.userToken(REALM, "sub-rg-nobody"), "bytes=-1024");
        assertThat(r.getStatus().value()).isIn(403, 404);
        assertThat(s3.bytesFromStorage()).isZero();
    }

    private EntityExchangeResult<byte[]> datalake(String range) {
        s3.reset();
        return large().get().uri("/api/v1/data?download&path=exports/gros.parquet")
                .accept(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-Tenant", TENANT).header("Authorization", admin())
                .headers(h -> {
                    if (range != null) {
                        h.set(HttpHeaders.RANGE, range);
                    }
                })
                .exchange().expectBody(byte[].class).returnResult();
    }

    @Test
    @DisplayName("2026-10-31, lac du locataire (/data?download) : bytes=-65536 → 206 et ~64 Kio sortis de S3 ; a-b exact ; hors du fichier → 416 ; sans Range → 200 entier + Accept-Ranges")
    void aDatalakeFile() {
        EntityExchangeResult<byte[]> tail = datalake("bytes=-65536");
        assertThat(tail.getStatus().value()).as(new String(tail.getResponseBody() == null ? new byte[0] : tail.getResponseBody())).isEqualTo(206);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 65536) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(tail.getResponseHeaders().getContentLength()).isEqualTo(65536);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("exports/gros.parquet");
        assertThat(tail.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 65536, SIZE));
        assertThat(s3.bytesFromStorage()).as("octets sortis de S3").isGreaterThanOrEqualTo(65536).isLessThan(65536 + HEADERS);

        EntityExchangeResult<byte[]> middle = datalake("bytes=4-1027");
        assertThat(middle.getStatus().value()).isEqualTo(206);
        assertThat(middle.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes 4-1027/" + SIZE);
        assertThat(middle.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, 4, 1028));

        EntityExchangeResult<byte[]> beyond = datalake("bytes=" + SIZE + "-");
        assertThat(beyond.getStatus().value()).isEqualTo(416);
        assertThat(beyond.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);

        EntityExchangeResult<byte[]> whole = datalake(null);
        assertThat(whole.getStatus().value()).isEqualTo(200);
        assertThat(whole.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isNull();
        assertThat(whole.getResponseHeaders().getFirst(HttpHeaders.ACCEPT_RANGES)).isEqualTo("bytes");
        assertThat(whole.getResponseHeaders().getContentLength()).isEqualTo(SIZE);
        assertThat(whole.getResponseBody()).isEqualTo(content);
    }

    @Test
    @DisplayName("bibliothèque : bytes=-1024 → 206 (nom déposé dans Content-Disposition), ~1 Kio sorti de S3 ; sans Range → 200 entier")
    void aLibrary() {
        EntityExchangeResult<byte[]> tail = library("bytes=-1024");
        assertThat(tail.getStatus().value()).isEqualTo(206);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes " + (SIZE - 1024) + "-" + (SIZE - 1) + "/" + SIZE);
        assertThat(tail.getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("outils.parquet");
        assertThat(tail.getResponseBody()).isEqualTo(Arrays.copyOfRange(content, SIZE - 1024, SIZE));
        assertThat(s3.bytesFromStorage()).isLessThan(1024 + HEADERS);

        EntityExchangeResult<byte[]> unsatisfiable = library("bytes=-0");
        assertThat(unsatisfiable.getStatus().value()).isEqualTo(416);
        assertThat(unsatisfiable.getResponseHeaders().getFirst(HttpHeaders.CONTENT_RANGE)).isEqualTo("bytes */" + SIZE);

        EntityExchangeResult<byte[]> whole = library(null);
        assertThat(whole.getStatus().value()).isEqualTo(200);
        assertThat(whole.getResponseBody()).isEqualTo(content);
    }
}
