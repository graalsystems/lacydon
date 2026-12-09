// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.blob.project.s3;

import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.LogEntry;
import graal.systems.system.LogLines;
import graal.systems.system.adapter.RunLogArchiveAdapter;
import graal.systems.system.blob.s3.S3BlobStorageClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Archive du journal d'un run dans le bucket {@code projects} du locataire :
 * {@code <projectId>/runs/<runId>/logs.ndjson.gz}, une ligne JSON par entrée ({@code at},
 * {@code source}, {@code level}, {@code message}), dans l'ordre. Le bucket {@code projects} existe
 * pour tout locataire qui a un stockage objet ; {@code datalake-*}, lui, n'est pas toujours créé et
 * appartient aux utilisateurs.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class S3RunLogArchiveAdapter implements RunLogArchiveAdapter {

    static final MimeType NDJSON_GZIP = MimeType.valueOf("application/gzip");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, String>> LINE = new TypeReference<>() {
    };

    private final S3BlobStorageClient s3BlobStorageClient;

    static String key(String projectId, String runId) {
        return projectId + "/runs/" + runId + "/logs.ndjson.gz";
    }

    @Override
    public boolean isSupported(Tenant tenant) {
        return "s3".equals(tenant.getMetadata().any().get("projects-blob-storage-type"));
    }

    @Override
    public Mono<Void> write(Tenant tenant, String projectId, String runId, List<LogEntry> entries) {
        // Compression gzip : du calcul, hors de la boucle d'événements.
        return Blocking.call(() -> encode(entries))
                .flatMap(bytes -> this.s3BlobStorageClient.saveFile(tenant.getMetadata(), S3ProjectBlobStorageAdapter.PROJECTS, bucket(tenant),
                        NDJSON_GZIP, key(projectId, runId), "logs.ndjson.gz",
                        Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes))))
                .then();
    }

    @Override
    public Mono<List<LogEntry>> read(Tenant tenant, String projectId, String runId) {
        return this.s3BlobStorageClient.downloadBlob(tenant.getMetadata(), S3ProjectBlobStorageAdapter.PROJECTS, bucket(tenant), key(projectId, runId))
                .flatMap(blob -> DataBufferUtils.join(blob.toDataBuffer()))
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return decode(bytes);
                })
                .onErrorResume(S3RunLogArchiveAdapter::missing, e -> Mono.empty());
    }

    @Override
    public Mono<Void> delete(Tenant tenant, String projectId, String runId) {
        return this.s3BlobStorageClient.deleteFile(tenant.getMetadata(), S3ProjectBlobStorageAdapter.PROJECTS, bucket(tenant), key(projectId, runId));
    }

    private static String bucket(Tenant tenant) {
        return graal.systems.core.TenantStorage.require(tenant.getMetadata(), "projects-blob-storage-bucket");
    }

    private static boolean missing(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof NoSuchKeyException) {
                return true;
            }
        }
        return false;
    }

    static byte[] encode(List<LogEntry> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Writer writer = new OutputStreamWriter(new GZIPOutputStream(out), StandardCharsets.UTF_8)) {
            for (LogEntry entry : entries) {
                Map<String, String> line = new LinkedHashMap<>();
                line.put("at", entry.getAt().toString());
                line.put("source", entry.getSource());
                line.put("level", entry.getLevel());
                line.put("message", entry.getMessage());
                writer.write(JSON.writeValueAsString(line));
                writer.write('\n');
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    static List<LogEntry> decode(byte[] bytes) {
        List<LogEntry> entries = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(new ByteArrayInputStream(bytes)), StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank()) {
                    continue;
                }
                Map<String, String> fields = JSON.readValue(line, LINE);
                entries.add(LogLines.entry(Instant.parse(fields.get("at")), fields.get("source"), fields.get("message"), fields.get("level")));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return entries;
    }
}
