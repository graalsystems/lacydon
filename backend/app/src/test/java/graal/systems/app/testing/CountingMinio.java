package graal.systems.app.testing;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.core.async.AsyncRequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A REAL S3 storage (MinIO, Testcontainers) behind a TCP relay that COUNTS the bytes leaving the storage.
 * This counter is what proves that a bounded download ({@code Range}) only pulls the requested range
 * from storage, and not the whole object read and then cut.
 *
 * <p>The relay copies bytes as they are, rewriting nothing: the client's SigV4 signature (computed over
 * the relay's host, which it sends in {@code Host}) is verified by MinIO on that same {@code Host}.
 * What is counted includes the response headers (a few hundred bytes per request).</p>
 *
 * <p>Image pinned by its digest and PULLABLE: {@code cgr.dev/chainguard/minio} (MinIO
 * RELEASE.2026-10-23, recorded on 2026-11-04). The previous pin, {@code minio/minio@sha256:14cea493…} of
 * 2025-09-07, only existed in one workstation's cache: MinIO no longer publishes images on Docker Hub, and a
 * fresh workstation or CI failed with {@code ContainerFetchException} (404). Override:
 * {@code GRAAL_TEST_MINIO_IMAGE}. TEST credentials, of no consequence: the container is disposable.</p>
 */
public final class CountingMinio implements AutoCloseable {

    public static final String IMAGE = System.getenv().getOrDefault("GRAAL_TEST_MINIO_IMAGE",
            "cgr.dev/chainguard/minio@sha256:3c60a2a8c4d33409a9bc7a623a7fcbfb4605adc3d89422d2f53b3f673a6e5597");
    public static final String ACCESS_KEY = "graal-test";
    public static final String SECRET_KEY = "graal-test-minio";
    public static final String REGION = "us-east-1";

    private final GenericContainer<?> minio;
    private final ServerSocket relay;
    private final AtomicLong fromStorage = new AtomicLong();
    private final AtomicLong requests = new AtomicLong();
    private final S3AsyncClient admin;

    @SuppressWarnings("resource")
    private CountingMinio() throws IOException {
        this.minio = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withEnv(Map.of("MINIO_ROOT_USER", ACCESS_KEY, "MINIO_ROOT_PASSWORD", SECRET_KEY))
                .withCommand("server", "/data")
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)));
        this.minio.start();
        this.relay = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().name("minio-relay").start(this::accept);
        this.admin = client(URI.create("http://" + host() + ":" + this.minio.getMappedPort(9000)));
    }

    public static CountingMinio start() {
        try {
            return new CountingMinio();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Docker Desktop publishes ports on 127.0.0.1 only: "localhost" may resolve to ::1. */
    private String host() {
        String host = this.minio.getHost();
        return "localhost".equals(host) ? "127.0.0.1" : host;
    }

    /** The endpoint TO GIVE to the code under test: that of the counting relay. */
    public String endpoint() {
        return "http://127.0.0.1:" + this.relay.getLocalPort();
    }

    /** Bytes that left the storage (response bodies and headers) since the last {@link #reset()}. */
    public long bytesFromStorage() {
        return this.fromStorage.get();
    }

    /** Connections opened to the storage since the last {@link #reset()}. */
    public long connections() {
        return this.requests.get();
    }

    public void reset() {
        this.fromStorage.set(0);
        this.requests.set(0);
    }

    public void createBucket(String bucket) {
        this.admin.createBucket(CreateBucketRequest.builder().bucket(bucket).build()).join();
    }

    /** Uploads an object DIRECTLY (bypassing the relay: nothing is counted). */
    public void put(String bucket, String key, byte[] content, String contentType, String filename) {
        PutObjectRequest.Builder request = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType);
        if (filename != null) {
            request.metadata(Map.of("filename", filename));
        }
        this.admin.putObject(request.build(), AsyncRequestBody.fromBytes(content)).join();
    }

    private static S3AsyncClient client(URI endpoint) {
        return S3AsyncClient.builder()
                .region(Region.of(REGION))
                .credentialsProvider(() -> AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).checksumValidationEnabled(false).build())
                .endpointOverride(endpoint)
                .build();
    }

    private void accept() {
        while (!this.relay.isClosed()) {
            try {
                Socket client = this.relay.accept();
                Socket storage = new Socket(host(), this.minio.getMappedPort(9000));
                this.requests.incrementAndGet();
                Thread.ofVirtual().start(() -> pump(client, storage, null));
                Thread.ofVirtual().start(() -> pump(storage, client, this.fromStorage));
            } catch (IOException e) {
                if (!this.relay.isClosed()) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    private static void pump(Socket from, Socket to, AtomicLong counter) {
        byte[] buffer = new byte[16 * 1024];
        try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                out.write(buffer, 0, read);
                out.flush();
                if (counter != null) {
                    counter.addAndGet(read);
                }
            }
        } catch (IOException e) {
            // connection closed on one side: close the other
        } finally {
            close(from);
            close(to);
        }
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // already closed
        }
    }

    @Override
    public void close() {
        try {
            this.relay.close();
        } catch (IOException e) {
            // already closed
        }
        this.admin.close();
        this.minio.stop();
    }

    /** For test logs: the relay's address. */
    @Override
    public String toString() {
        return "CountingMinio[" + endpoint() + " -> " + new InetSocketAddress(host(), this.minio.getMappedPort(9000)) + "]";
    }
}
