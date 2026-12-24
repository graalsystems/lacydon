package graal.systems.system.blob.azure;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.Bucket;
import graal.systems.system.File;
import graal.systems.system.StoredObject;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The journey of an Azure bucket through the {@code BucketStorageAdapter} port, the same against Azurite
 * ({@link AzureBucketStorageAdapterAzuriteTest}) and against a real storage account
 * ({@link AzureBucketStorageAdapterLiveTest}): empty folder, upload (small file, empty file, multi-block
 * file), one-level listing, download, absence, recursive listing, deletion,
 * refusal of a path that climbs up. The bucket must be EMPTY under its base at the start; it is at the end.
 */
final class AzureBucketScenario {

    static final byte[] CSV = "region,mwh\nIDF,12.5\nPACA,8.25\n".getBytes(StandardCharsets.UTF_8);

    private AzureBucketScenario() {
    }

    static void run(AzureBucketStorageAdapter adapter, Tenant tenant, Bucket bucket) throws Exception {
        assertThat(adapter.isSupported(tenant, bucket)).isTrue();
        assertThat(adapter.getChildren(tenant, bucket, "/").collectList().block()).as("bucket empty at the start").isEmpty();

        // 9 MB: three 4 MB blocks, arriving in 64 KB chunks as from a multipart part.
        byte[] large = new byte[9 * 1024 * 1024 + 17];
        new Random(42).nextBytes(large);

        adapter.uploadFile(tenant, bucket, "/", Flux.just(blob("measurements.csv", "text/csv", CSV))).block();
        adapter.uploadFile(tenant, bucket, "raw/", Flux.just(
                blob("empty.bin", "application/octet-stream", new byte[0]),
                blob("large.bin", "application/octet-stream", large))).block();
        adapter.ensureFolder(tenant, bucket, "archives").block();

        List<File> root = adapter.getChildren(tenant, bucket, "/").collectList().block();
        assertThat(root).extracting(File::getName).containsExactlyInAnyOrder("measurements.csv", "raw/", "archives/");
        File csv = root.stream().filter(f -> f.getName().equals("measurements.csv")).findFirst().orElseThrow();
        assertThat(csv.isDirectory()).isFalse();
        assertThat(csv.getPath()).isEqualTo("measurements.csv");
        assertThat(csv.getMetadata().getSize()).isEqualTo(CSV.length);
        assertThat(csv.getMetadata().getContentType()).isEqualTo(MimeType.valueOf("text/csv"));
        assertThat(csv.getMetadata().getFilename()).isEqualTo("measurements.csv");
        assertThat(csv.getMetadata().getLastModified()).isNotNull();
        assertThat(root.stream().filter(File::isDirectory).map(File::getPath)).containsExactlyInAnyOrder("raw/", "archives/");

        List<File> raw = adapter.getChildren(tenant, bucket, "raw/").collectList().block();
        assertThat(raw).extracting(File::getName).containsExactlyInAnyOrder("empty.bin", "large.bin");
        assertThat(raw).extracting(File::getPath).containsExactlyInAnyOrder("raw/empty.bin", "raw/large.bin");
        assertThat(raw.stream().filter(f -> f.getName().equals("large.bin")).findFirst().orElseThrow().getMetadata().getSize()).isEqualTo(large.length);

        Blob downloaded = adapter.downloadFile(tenant, bucket, "measurements.csv").block();
        assertThat(downloaded).isNotNull();
        assertThat(downloaded.toBytes().block()).isEqualTo(CSV);
        assertThat(downloaded.getMetadata().getSize()).isEqualTo(CSV.length);
        assertThat(downloaded.getMetadata().getContentType()).isEqualTo(MimeType.valueOf("text/csv"));
        Blob big = adapter.downloadFile(tenant, bucket, "/raw/large.bin").block();
        assertThat(sha256(big.toBytes().block())).isEqualTo(sha256(large));
        assertThat(adapter.downloadFile(tenant, bucket, "absent.csv").blockOptional()).as("absent: empty, not an error").isEmpty();

        List<StoredObject> objects = adapter.listObjects(tenant, bucket, "", 100).collectList().block();
        assertThat(objects).extracting(StoredObject::key)
                .containsExactlyInAnyOrder("measurements.csv", "raw/empty.bin", "raw/large.bin", "archives/keep");
        assertThat(adapter.listObjects(tenant, bucket, "raw/", 1).collectList().block()).hasSize(1);

        assertThatThrownBy(() -> adapter.downloadFile(tenant, bucket, "../outside-the-bucket").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("BUCKET_INVALID");

        adapter.deleteFiles(tenant, bucket, List.of("measurements.csv", "absent.csv")).block();
        assertThat(adapter.getChildren(tenant, bucket, "/").collectList().block()).extracting(File::getName)
                .containsExactlyInAnyOrder("raw/", "archives/");

        adapter.deleteFiles(tenant, bucket, List.of("raw/empty.bin", "raw/large.bin", "archives/keep")).block();
        assertThat(adapter.getChildren(tenant, bucket, "/").collectList().block()).as("empty at the end").isEmpty();
    }

    static Blob blob(String filename, String contentType, byte[] content) {
        List<DataBuffer> chunks = new ArrayList<>();
        for (int offset = 0; offset < content.length; offset += 64 * 1024) {
            chunks.add(DefaultDataBufferFactory.sharedInstance.wrap(Arrays.copyOfRange(content, offset, Math.min(content.length, offset + 64 * 1024))));
        }
        ByteBufferBlob blob = new ByteBufferBlob();
        blob.setData(Flux.fromIterable(chunks));
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename(filename);
        metadata.setSize((long) content.length);
        metadata.setContentType(MimeType.valueOf(contentType));
        blob.setMetadata(metadata);
        return blob;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
