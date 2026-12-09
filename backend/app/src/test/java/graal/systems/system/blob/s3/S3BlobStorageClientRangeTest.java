// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob.s3;

import graal.systems.app.testing.CountingMinio;
import graal.systems.core.BlobDownload;
import graal.systems.core.ByteRange;
import graal.systems.core.ContentRange;
import graal.systems.core.Metadata;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le téléchargement BORNÉ du client S3 (2026-10-30, aperçu des gros Parquet) contre un VRAI MinIO, à travers un
 * relais qui compte les octets sortis du stockage : la plage part dans le {@code GetObject}, et seule elle sort
 * de S3 — pas l'objet entier lu puis coupé.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class S3BlobStorageClientRangeTest {

    static final String BUCKET = "graal-range";
    static final int SIZE = 8 * 1024 * 1024;
    /** En-têtes d'une réponse S3 : quelques centaines d'octets ; large marge, mais très loin de l'objet. */
    static final long HEADERS = 4 * 1024;

    static CountingMinio s3;
    static S3BlobStorageClient client;
    static Metadata metadata;
    static byte[] content;

    @BeforeAll
    static void start() {
        s3 = CountingMinio.start();
        s3.createBucket(BUCKET);
        content = new byte[SIZE];
        new Random(42).nextBytes(content);
        s3.put(BUCKET, "gros.parquet", content, "application/octet-stream", "gros.parquet");
        s3.put(BUCKET, "vide.txt", new byte[0], "text/plain", "vide.txt");
        client = new S3BlobStorageClient(() -> Instant.parse("2026-10-30T00:00:00Z"));
        client.init();
        metadata = new Metadata();
        metadata.set("libraries-blob-storage-access-id", CountingMinio.ACCESS_KEY);
        metadata.set("libraries-blob-storage-access-secret", CountingMinio.SECRET_KEY);
        metadata.set("libraries-blob-storage-region", CountingMinio.REGION);
        metadata.set("libraries-blob-storage-endpoint", s3.endpoint());
        metadata.set("libraries-blob-storage-path-style-access", "true");
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        if (s3 != null) {
            s3.close();
        }
    }

    private static BlobDownload download(String key, ByteRange range) {
        s3.reset();
        return client.downloadBlob(metadata, "libraries", BUCKET, key, range).block(Duration.ofSeconds(30));
    }

    private static byte[] body(BlobDownload download) {
        return switch (download) {
            case BlobDownload.Whole w -> w.blob().toBytes().block(Duration.ofSeconds(30));
            case BlobDownload.Partial p -> p.blob().toBytes().block(Duration.ofSeconds(30));
            case BlobDownload.Unsatisfiable u -> new byte[0];
        };
    }

    @Test
    @DisplayName("bytes=-N : les N derniers octets, Content-Range relu de S3, et seuls ~N octets sortent du stockage")
    void aSuffixReadsOnlyTheTail() {
        BlobDownload d = download("gros.parquet", ByteRange.suffix(1024));
        assertThat(d).isInstanceOf(BlobDownload.Partial.class);
        BlobDownload.Partial p = (BlobDownload.Partial) d;
        assertThat(p.range()).isEqualTo(new ContentRange(SIZE - 1024, SIZE - 1, SIZE));
        assertThat(p.blob().getMetadata().getSize()).as("taille de l'objet ENTIER").isEqualTo(SIZE);
        assertThat(p.blob().getMetadata().getFilename()).isEqualTo("gros.parquet");
        assertThat(body(d)).isEqualTo(Arrays.copyOfRange(content, SIZE - 1024, SIZE));
        assertThat(s3.bytesFromStorage()).as("octets sortis de S3 pour 1 Kio demandé sur 8 Mio")
                .isGreaterThanOrEqualTo(1024).isLessThan(1024 + HEADERS);
    }

    @Test
    @DisplayName("bytes=a-b et bytes=a- : exactement la plage ; une fin au-delà de l'objet est ramenée à la fin")
    void firstLastAndOpenEnded() {
        BlobDownload middle = download("gros.parquet", ByteRange.of(1_000_000, 1_065_535));
        assertThat(((BlobDownload.Partial) middle).range()).isEqualTo(new ContentRange(1_000_000, 1_065_535, SIZE));
        assertThat(body(middle)).isEqualTo(Arrays.copyOfRange(content, 1_000_000, 1_065_536));
        assertThat(s3.bytesFromStorage()).isLessThan(65_536 + HEADERS);

        BlobDownload open = download("gros.parquet", ByteRange.from(SIZE - 10));
        assertThat(((BlobDownload.Partial) open).range()).isEqualTo(new ContentRange(SIZE - 10, SIZE - 1, SIZE));

        BlobDownload beyond = download("gros.parquet", ByteRange.of(SIZE - 4, SIZE + 1000));
        assertThat(((BlobDownload.Partial) beyond).range()).isEqualTo(new ContentRange(SIZE - 4, SIZE - 1, SIZE));
        assertThat(body(beyond)).hasSize(4);
    }

    @Test
    @DisplayName("un suffixe plus long que l'objet le rend entier, en partie 0-(n-1)/n")
    void aLongSuffixIsTheWholeObject() {
        BlobDownload d = download("gros.parquet", ByteRange.suffix(SIZE * 2L));
        assertThat(((BlobDownload.Partial) d).range()).isEqualTo(new ContentRange(0, SIZE - 1, SIZE));
        assertThat(body(d)).isEqualTo(content);
    }

    @Test
    @DisplayName("hors de l'objet, bytes=-0, objet vide : 416 avec la taille (HEAD) ; objet absent : vide, comme sans plage")
    void unsatisfiableAndAbsent() {
        assertThat(download("gros.parquet", ByteRange.from(SIZE))).isEqualTo(new BlobDownload.Unsatisfiable(SIZE));
        assertThat(download("gros.parquet", ByteRange.suffix(0))).isEqualTo(new BlobDownload.Unsatisfiable(SIZE));
        assertThat(download("vide.txt", ByteRange.of(0, 99))).isEqualTo(new BlobDownload.Unsatisfiable(0));
        assertThat(download("absent.parquet", ByteRange.suffix(10))).isNull();
        assertThat(download("absent.parquet", ByteRange.suffix(0))).isNull();
    }

    @Test
    @DisplayName("sans plage : l'objet entier, comme avant (Accept-Ranges annoncé)")
    void withoutRangeTheWholeObject() {
        BlobDownload d = download("gros.parquet", null);
        assertThat(d).isInstanceOf(BlobDownload.Whole.class);
        assertThat(((BlobDownload.Whole) d).rangesAccepted()).isTrue();
        assertThat(((BlobDownload.Whole) d).blob().getMetadata().getSize()).isEqualTo(SIZE);
        assertThat(body(d)).isEqualTo(content);
        assertThat(s3.bytesFromStorage()).isGreaterThanOrEqualTo(SIZE);
    }
}
