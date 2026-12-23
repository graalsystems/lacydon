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
 * The BOUNDED download of the S3 client (2026-10-30, preview of large Parquet files) against a REAL MinIO,
 * through a relay that counts the bytes leaving the storage: the range goes into the {@code GetObject}, and only
 * it leaves S3 — not the whole object read and then cut.
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class S3BlobStorageClientRangeTest {

    static final String BUCKET = "graal-range";
    static final int SIZE = 8 * 1024 * 1024;
    /** Headers of an S3 response: a few hundred bytes; a wide margin, but very far from the object. */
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
        s3.put(BUCKET, "large.parquet", content, "application/octet-stream", "large.parquet");
        s3.put(BUCKET, "empty.txt", new byte[0], "text/plain", "empty.txt");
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
    @DisplayName("bytes=-N: the last N bytes, Content-Range reread from S3, and only ~N bytes come out of storage")
    void aSuffixReadsOnlyTheTail() {
        BlobDownload d = download("large.parquet", ByteRange.suffix(1024));
        assertThat(d).isInstanceOf(BlobDownload.Partial.class);
        BlobDownload.Partial p = (BlobDownload.Partial) d;
        assertThat(p.range()).isEqualTo(new ContentRange(SIZE - 1024, SIZE - 1, SIZE));
        assertThat(p.blob().getMetadata().getSize()).as("size of the WHOLE object").isEqualTo(SIZE);
        assertThat(p.blob().getMetadata().getFilename()).isEqualTo("large.parquet");
        assertThat(body(d)).isEqualTo(Arrays.copyOfRange(content, SIZE - 1024, SIZE));
        assertThat(s3.bytesFromStorage()).as("bytes out of S3 for 1 KiB requested on 8 MiB")
                .isGreaterThanOrEqualTo(1024).isLessThan(1024 + HEADERS);
    }

    @Test
    @DisplayName("bytes=a-b and bytes=a-: exactly the range; an end beyond the object is brought back to the end")
    void firstLastAndOpenEnded() {
        BlobDownload middle = download("large.parquet", ByteRange.of(1_000_000, 1_065_535));
        assertThat(((BlobDownload.Partial) middle).range()).isEqualTo(new ContentRange(1_000_000, 1_065_535, SIZE));
        assertThat(body(middle)).isEqualTo(Arrays.copyOfRange(content, 1_000_000, 1_065_536));
        assertThat(s3.bytesFromStorage()).isLessThan(65_536 + HEADERS);

        BlobDownload open = download("large.parquet", ByteRange.from(SIZE - 10));
        assertThat(((BlobDownload.Partial) open).range()).isEqualTo(new ContentRange(SIZE - 10, SIZE - 1, SIZE));

        BlobDownload beyond = download("large.parquet", ByteRange.of(SIZE - 4, SIZE + 1000));
        assertThat(((BlobDownload.Partial) beyond).range()).isEqualTo(new ContentRange(SIZE - 4, SIZE - 1, SIZE));
        assertThat(body(beyond)).hasSize(4);
    }

    @Test
    @DisplayName("a suffix longer than the object returns it whole, as part 0-(n-1)/n")
    void aLongSuffixIsTheWholeObject() {
        BlobDownload d = download("large.parquet", ByteRange.suffix(SIZE * 2L));
        assertThat(((BlobDownload.Partial) d).range()).isEqualTo(new ContentRange(0, SIZE - 1, SIZE));
        assertThat(body(d)).isEqualTo(content);
    }

    @Test
    @DisplayName("outside the object, bytes=-0, empty object: 416 with the size (HEAD); absent object: empty, as without a range")
    void unsatisfiableAndAbsent() {
        assertThat(download("large.parquet", ByteRange.from(SIZE))).isEqualTo(new BlobDownload.Unsatisfiable(SIZE));
        assertThat(download("large.parquet", ByteRange.suffix(0))).isEqualTo(new BlobDownload.Unsatisfiable(SIZE));
        assertThat(download("empty.txt", ByteRange.of(0, 99))).isEqualTo(new BlobDownload.Unsatisfiable(0));
        assertThat(download("absent.parquet", ByteRange.suffix(10))).isNull();
        assertThat(download("absent.parquet", ByteRange.suffix(0))).isNull();
    }

    @Test
    @DisplayName("without a range: the whole object, as before (Accept-Ranges announced)")
    void withoutRangeTheWholeObject() {
        BlobDownload d = download("large.parquet", null);
        assertThat(d).isInstanceOf(BlobDownload.Whole.class);
        assertThat(((BlobDownload.Whole) d).rangesAccepted()).isTrue();
        assertThat(((BlobDownload.Whole) d).blob().getMetadata().getSize()).isEqualTo(SIZE);
        assertThat(body(d)).isEqualTo(content);
        assertThat(s3.bytesFromStorage()).isGreaterThanOrEqualTo(SIZE);
    }
}
