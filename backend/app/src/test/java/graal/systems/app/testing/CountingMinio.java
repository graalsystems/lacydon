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
 * Un VRAI stockage S3 (MinIO, Testcontainers) derrière un relais TCP qui COMPTE les octets sortis du stockage.
 * C'est ce compteur qui prouve qu'un téléchargement borné ({@code Range}) ne tire du stockage que la plage
 * demandée, et pas l'objet entier lu puis coupé.
 *
 * <p>Le relais recopie les octets tels quels, sans rien réécrire : la signature SigV4 du client (calculée sur
 * l'hôte du relais, qu'il envoie dans {@code Host}) est vérifiée par MinIO sur ce même {@code Host}.
 * Ce qui est compté inclut les en-têtes des réponses (quelques centaines d'octets par requête).</p>
 *
 * <p>Image épinglée par son condensé et TIRABLE : {@code cgr.dev/chainguard/minio} (MinIO
 * RELEASE.2026-10-23, relevée le 2026-11-04). L'épingle précédente, {@code minio/minio@sha256:14cea493…} du
 * 2025-09-07, n'existait que dans le cache d'un poste : MinIO ne publie plus d'image sur Docker Hub, et un poste
 * neuf ou la CI sortaient en {@code ContainerFetchException} (404). Surcharge : {@code GRAAL_TEST_MINIO_IMAGE}.
 * Identifiants de TEST, sans portée : le conteneur est jetable.</p>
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

    /** Docker Desktop publie les ports sur 127.0.0.1 seulement : « localhost » peut se résoudre en ::1. */
    private String host() {
        String host = this.minio.getHost();
        return "localhost".equals(host) ? "127.0.0.1" : host;
    }

    /** L'endpoint À DONNER au code testé : celui du relais qui compte. */
    public String endpoint() {
        return "http://127.0.0.1:" + this.relay.getLocalPort();
    }

    /** Octets sortis du stockage (corps et en-têtes des réponses) depuis le dernier {@link #reset()}. */
    public long bytesFromStorage() {
        return this.fromStorage.get();
    }

    /** Connexions ouvertes vers le stockage depuis le dernier {@link #reset()}. */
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

    /** Dépose un objet DIRECTEMENT (hors relais : rien n'est compté). */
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
            // connexion fermée d'un côté : on ferme l'autre
        } finally {
            close(from);
            close(to);
        }
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // déjà fermée
        }
    }

    @Override
    public void close() {
        try {
            this.relay.close();
        } catch (IOException e) {
            // déjà fermé
        }
        this.admin.close();
        this.minio.stop();
    }

    /** Pour les journaux de test : l'adresse du relais. */
    @Override
    public String toString() {
        return "CountingMinio[" + endpoint() + " -> " + new InetSocketAddress(host(), this.minio.getMappedPort(9000)) + "]";
    }
}
