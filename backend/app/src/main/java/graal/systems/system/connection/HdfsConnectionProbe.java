package graal.systems.system.connection;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * HDFS (pont F1.5, lot L07) par WebHDFS : {@code LISTSTATUS}, {@code GETFILESTATUS}, {@code OPEN}.
 * Authentification simple ({@code user.name}) seulement : le SPNEGO du lot H1 (ADR 0105) est retiré de graal-api au lot
 * K4 de l'ADR 0114 (2026-11-25) — une connexion kerbérisée se teste par un run, et ne s'inspecte plus d'ici (501).
 * La lecture d'un fichier passe par la redirection du namenode vers un datanode : la redirection est
 * suivie À LA MAIN, une fois, et l'hôte du datanode passe lui aussi la politique de destination.
 */
@Slf4j
@Component
public class HdfsConnectionProbe implements ConnectionProbeAdapter {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DestinationPolicy destinations = DestinationPolicy.STRICT;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Value("${graal.connections.allowed-cidrs:}")
    void setAllowedCidrs(String cidrs) {
        this.destinations = DestinationPolicy.of(cidrs);
    }

    @Override
    public boolean supports(String type) {
        return DataConnection.HDFS.equals(type);
    }

    /** L'authentification d'une requête au namenode : simple seulement (ADR 0114, K4). */
    @FunctionalInterface
    private interface Auth {
        HttpRequest.Builder apply(HttpRequest.Builder request, String host) throws Exception;

        Auth SIMPLE = (request, host) -> request;
    }

    private URI uri(DataConnection c, String path, String op) {
        String host = Probes.checkHost(this.destinations, c.getHost());
        StringBuilder query = new StringBuilder("op=").append(op);
        if (c.getUsername() != null && !c.kerberos()) {
            query.append("&user.name=").append(URLEncoder.encode(c.getUsername(), StandardCharsets.UTF_8));
        }
        String encoded = java.util.Arrays.stream(path.split("/"))
                .map(s -> URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"))
                .collect(java.util.stream.Collectors.joining("/"));
        return URI.create("http://" + host + ":" + c.effectivePort() + "/webhdfs/v1" + (encoded.startsWith("/") ? encoded : "/" + encoded) + "?" + query);
    }

    private HttpResponse<InputStream> send(URI uri) throws IOException, InterruptedException {
        return send(uri, Auth.SIMPLE);
    }

    private HttpResponse<InputStream> send(URI uri, Auth auth) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        try {
            request = auth.apply(request, uri.getHost());
        } catch (IOException | InterruptedException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            log.warn("WebHDFS authentication failed for {}: {}", uri.getHost(), e.getClass().getSimpleName());
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS authentication failed");
        }
        return this.client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private JsonNode json(URI uri, Auth auth) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = send(uri, auth);
        byte[] body;
        try (InputStream in = response.body()) {
            body = FilePreviews.readAtMost(in, 8L * 1024 * 1024);
        }
        if (response.statusCode() == 404) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("no such file or directory");
        }
        if (response.statusCode() == 401) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS answered HTTP 401 (authentication refused)");
        }
        if (response.statusCode() != 200) {
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS answered HTTP " + response.statusCode());
        }
        return JSON.readTree(body);
    }

    /**
     * Exécute {@code work} en authentification simple. Une connexion KERBÉRISÉE n'est jamais servie ici : depuis le lot
     * K4 de l'ADR 0114 (2026-11-25), graal-api ne parle plus Kerberos au KDC d'un client ; son test passe par un run
     * ({@code ConnectionTestRuns}), son inspection est coupée ({@code DataConnectionManager}, 501). Seconde barrière.
     */
    private <T> T authenticated(DataConnection c, String secret, Probe<T> work) throws Exception {
        if (c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity()) {
            throw new graal.systems.core.FeatureDisabledException("connection.kerberos.inspect");
        }
        return work.run(Auth.SIMPLE);
    }

    @FunctionalInterface
    private interface Probe<T> {
        T run(Auth auth) throws Exception;
    }

    @Override
    public ConnectionTestResult test(DataConnection c, String secret) {
        long start = System.nanoTime();
        try {
            return authenticated(c, secret, auth -> testWith(c, auth, start));
        } catch (graal.systems.core.InternalException e) {
            if ("CONNECTION_INVALID".equals(e.getError().getCode()) && e.getMessage() != null
                    && (e.getMessage().contains("HTTP") || e.getMessage().contains("Kerberos"))) {
                return Probes.result(false, start, e.getError().getMessage(), "hdfs");
            }
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Probes.result(false, start, "interrupted", null);
        } catch (Exception e) {
            log.warn("Connection {} (hdfs) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            return Probes.result(false, start, "WebHDFS unreachable", null);
        }
    }

    private ConnectionTestResult testWith(DataConnection c, Auth auth, long start) throws IOException, InterruptedException {
        JsonNode status = json(uri(c, Probes.join(c.getPath(), null), "GETFILESTATUS"), auth);
        boolean ok = status.has("FileStatus");
        return Probes.result(ok, start, ok ? "WebHDFS reachable" : "unexpected WebHDFS answer", "hdfs");
    }

    @Override
    public ConnectionInspection inspect(DataConnection c, String secret, String object, int limit) {
        try {
            return authenticated(c, secret, auth -> inspectWith(c, auth, object, limit));
        } catch (graal.systems.core.InternalException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("interrupted");
        } catch (Exception e) {
            log.warn("Connection {} (hdfs) unreachable: {}", c.getId(), e.getClass().getSimpleName());
            throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS unreachable");
        }
    }

    private ConnectionInspection inspectWith(DataConnection c, Auth auth, String object, int limit) throws IOException, InterruptedException {
        long start = System.nanoTime();
        String path = Probes.join(c.getPath(), object);
        JsonNode status = json(uri(c, path, "GETFILESTATUS"), auth).path("FileStatus");
        ConnectionInspection inspection;
        if ("DIRECTORY".equals(status.path("type").asString(""))) {
            inspection = new ConnectionInspection();
            JsonNode entries = json(uri(c, path, "LISTSTATUS"), auth).path("FileStatuses").path("FileStatus");
            int n = 0;
            for (JsonNode e : entries) {
                if (n++ == 1000) {
                    inspection.setTruncated(true);
                    break;
                }
                boolean dir = "DIRECTORY".equals(e.path("type").asString(""));
                inspection.getObjects().add(new ConnectionInspection.Entry(e.path("pathSuffix").asString(""),
                        dir ? "directory" : "file", dir ? null : e.path("length").asLong()));
            }
        } else {
            if (status.path("length").asLong() > Probes.MAX_PREVIEW_BYTES) {
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("file too large to preview (more than " + Probes.MAX_PREVIEW_BYTES + " bytes)");
            }
            HttpResponse<InputStream> open = send(uri(c, path, "OPEN"), auth);
            if (open.statusCode() == 307 || open.statusCode() == 302) {
                open.body().close();
                URI datanode = URI.create(open.headers().firstValue("location").orElseThrow(
                        () -> StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS redirect without location")));
                if (!"http".equalsIgnoreCase(datanode.getScheme())) {
                    throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS redirect is not http");
                }
                Probes.checkHost(this.destinations, datanode.getHost());
                open = send(datanode);
            }
            if (open.statusCode() != 200) {
                open.body().close();
                throw StandardErrorCodes.CONNECTION_INVALID.wrapAsException("WebHDFS answered HTTP " + open.statusCode());
            }
            byte[] content;
            try (InputStream in = open.body()) {
                content = FilePreviews.readAtMost(in, Probes.MAX_PREVIEW_BYTES);
            }
            inspection = FilePreviews.preview(path, content, limit);
        }
        inspection.setObject(object);
        inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
        return inspection;
    }
}
