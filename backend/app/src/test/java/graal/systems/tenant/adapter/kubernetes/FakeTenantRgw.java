package graal.systems.tenant.adapter.kubernetes;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.twonote.rgwadmin4j.RgwAdmin;
import org.twonote.rgwadmin4j.impl.RgwAdminException;
import org.twonote.rgwadmin4j.model.S3Credential;
import org.twonote.rgwadmin4j.model.User;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le RGW Ceph d'un LOCATAIRE, en mémoire et à état (2026-10-30, lac de données) : l'administration
 * ({@link #admin()} : utilisateurs, clés générées, buckets) et, derrière un vrai port HTTP du JDK, le S3 que
 * parle le SDK AWS de graal-api (HeadBucket, CreateBucket, PutObject, envoi en plusieurs parties, GetObject,
 * ListObjectsV2). Une requête S3 n'est servie que si l'identifiant de clé qu'elle présente appartient à un
 * utilisateur, et un bucket ne se voit que par son propriétaire.
 *
 * <p>Ce n'est PAS le dialecte du RGW, et la signature SigV4 n'est pas vérifiée (seul l'identifiant de clé
 * l'est) : la mesure qui compte reste un vrai RGW (non faite).</p>
 */
public final class FakeTenantRgw implements AutoCloseable {

    public record Key(String access, String secret) {
    }

    /** uid → clé S3 (la première, celle que l'adaptateur relit). */
    public final Map<String, Key> users = new ConcurrentHashMap<>();
    /** bucket → uid du propriétaire. */
    public final Map<String, String> buckets = new ConcurrentHashMap<>();
    /** {@code bucket/clé} → contenu. */
    public final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    /** Appels d'administration, dans l'ordre ({@code createUser energie-demo}, …). */
    public final List<String> adminCalls = new CopyOnWriteArrayList<>();
    /** Clés générées par {@code createUser} : le compte qui dit qu'aucune clé n'a tourné. */
    public final AtomicInteger generatedKeys = new AtomicInteger();

    private final Map<String, Map<Integer, byte[]>> uploads = new ConcurrentHashMap<>();
    private final HttpServer server;

    public FakeTenantRgw() {
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    /** L'endpoint S3 (et d'administration) du faux, {@code http://127.0.0.1:<port>}. */
    public String endpoint() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    /** Une panne : le port se ferme, toute requête S3 échoue en connexion refusée. */
    @Override
    public void close() {
        this.server.stop(0);
    }

    /** Un utilisateur posé à la main (une clé déjà en place). */
    public void user(String uid, String access, String secret) {
        this.users.put(uid, new Key(access, secret));
    }

    public long adminCalls(String method) {
        return this.adminCalls.stream().filter(c -> c.startsWith(method + " ")).count();
    }

    public RgwAdmin admin() {
        return (RgwAdmin) Proxy.newProxyInstance(RgwAdmin.class.getClassLoader(), new Class<?>[]{RgwAdmin.class}, (proxy, method, args) -> {
            if (method.getDeclaringClass() == Object.class) {
                return method.invoke(this, args);
            }
            this.adminCalls.add(method.getName() + (args == null ? "" : " " + args[0]));
            return switch (method.getName()) {
                case "createUser" -> {
                    String uid = (String) args[0];
                    if (this.users.containsKey(uid)) {
                        throw new RgwAdminException(409, "UserAlreadyExists");
                    }
                    int n = this.generatedKeys.incrementAndGet();
                    Key key = new Key("AK" + n + "-" + uid, "SK" + n + "-" + UUID.randomUUID());
                    this.users.put(uid, key);
                    yield user(uid, key);
                }
                case "getUserInfo" -> Optional.ofNullable(this.users.get((String) args[0])).map(k -> user((String) args[0], k));
                case "removeUser" -> {
                    String uid = (String) args[0];
                    this.users.remove(uid);
                    yield null;
                }
                case "removeBucket" -> {
                    String bucket = (String) args[0];
                    this.buckets.remove(bucket);
                    this.objects.keySet().removeIf(k -> k.startsWith(bucket + "/"));
                    yield null;
                }
                default -> throw new UnsupportedOperationException("FakeTenantRgw: " + method.getName());
            };
        });
    }

    private static User user(String uid, Key key) {
        S3Credential credential = new S3Credential();
        org.springframework.test.util.ReflectionTestUtils.setField(credential, "userId", uid);
        org.springframework.test.util.ReflectionTestUtils.setField(credential, "accessKey", key.access());
        org.springframework.test.util.ReflectionTestUtils.setField(credential, "secretKey", key.secret());
        User user = new User();
        user.setUserId(uid);
        user.setS3Credentials(List.of(credential));
        return user;
    }

    // ── S3, chemin « path-style » : /<bucket>[/<clé>] ─────────────────────────────────────────────

    private static final Pattern CREDENTIAL = Pattern.compile("Credential=([^/,\\s]+)/");

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = readBody(exchange);
            String uid = signer(exchange);
            if (uid == null) {
                error(exchange, 403, "InvalidAccessKeyId");
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            String[] parts = path.substring(1).split("/", 2);
            String bucket = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String key = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            String method = exchange.getRequestMethod();
            String owner = this.buckets.get(bucket);

            if (key.isEmpty() && "PUT".equals(method)) {
                if (owner != null) {
                    error(exchange, 409, owner.equals(uid) ? "BucketAlreadyOwnedByYou" : "BucketAlreadyExists");
                    return;
                }
                this.buckets.put(bucket, uid);
                send(exchange, 200, new byte[0], null);
                return;
            }
            if (owner == null) {
                error(exchange, 404, "NoSuchBucket");
                return;
            }
            if (!owner.equals(uid)) {
                error(exchange, 403, "AccessDenied");
                return;
            }
            if (key.isEmpty() && "HEAD".equals(method)) {
                send(exchange, 200, null, null);
            } else if (key.isEmpty() && "GET".equals(method)) {
                send(exchange, 200, list(bucket, query.getOrDefault("prefix", ""), query.get("delimiter")), "application/xml");
            } else if ("POST".equals(method) && query.containsKey("uploads")) {
                String id = UUID.randomUUID().toString();
                this.uploads.put(id, new TreeMap<>());
                send(exchange, 200, xml("<InitiateMultipartUploadResult><Bucket>" + bucket + "</Bucket><Key>" + esc(key)
                        + "</Key><UploadId>" + id + "</UploadId></InitiateMultipartUploadResult>"), "application/xml");
            } else if ("PUT".equals(method) && query.containsKey("uploadId")) {
                this.uploads.get(query.get("uploadId")).put(Integer.parseInt(query.get("partNumber")), body);
                exchange.getResponseHeaders().add("ETag", "\"part-" + query.get("partNumber") + "\"");
                send(exchange, 200, new byte[0], null);
            } else if ("POST".equals(method) && query.containsKey("uploadId")) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                for (byte[] part : this.uploads.remove(query.get("uploadId")).values()) {
                    all.write(part);
                }
                this.objects.put(bucket + "/" + key, all.toByteArray());
                send(exchange, 200, xml("<CompleteMultipartUploadResult><Bucket>" + bucket + "</Bucket><Key>" + esc(key)
                        + "</Key><ETag>\"done\"</ETag></CompleteMultipartUploadResult>"), "application/xml");
            } else if ("PUT".equals(method)) {
                this.objects.put(bucket + "/" + key, body);
                exchange.getResponseHeaders().add("ETag", "\"object\"");
                send(exchange, 200, new byte[0], null);
            } else if ("GET".equals(method) || "HEAD".equals(method)) {
                byte[] object = this.objects.get(bucket + "/" + key);
                if (object == null) {
                    error(exchange, 404, "NoSuchKey");
                    return;
                }
                exchange.getResponseHeaders().add("Last-Modified", "Thu, 29 Oct 2026 10:00:00 GMT");
                exchange.getResponseHeaders().add("ETag", "\"object\"");
                if ("HEAD".equals(method)) {
                    exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    send(exchange, 200, object, "application/octet-stream");
                }
            } else {
                error(exchange, 501, "NotImplemented");
            }
        }
    }

    private byte[] list(String bucket, String prefix, String delimiter) {
        StringBuilder contents = new StringBuilder();
        Map<String, Boolean> prefixes = new LinkedHashMap<>();
        new TreeMap<>(this.objects).forEach((k, v) -> {
            if (!k.startsWith(bucket + "/")) {
                return;
            }
            String name = k.substring(bucket.length() + 1);
            if (!name.startsWith(prefix)) {
                return;
            }
            int cut = delimiter == null ? -1 : name.indexOf(delimiter, prefix.length());
            if (cut >= 0) {
                prefixes.put(name.substring(0, cut + 1), true);
            } else {
                contents.append("<Contents><Key>").append(esc(name)).append("</Key><Size>").append(v.length)
                        .append("</Size><LastModified>2026-10-29T10:00:00.000Z</LastModified><ETag>\"object\"</ETag></Contents>");
            }
        });
        StringBuilder common = new StringBuilder();
        prefixes.keySet().forEach(p -> common.append("<CommonPrefixes><Prefix>").append(esc(p)).append("</Prefix></CommonPrefixes>"));
        return xml("<ListBucketResult><Name>" + bucket + "</Name><Prefix>" + esc(prefix) + "</Prefix><KeyCount>"
                + (prefixes.size()) + "</KeyCount><IsTruncated>false</IsTruncated>" + contents + common + "</ListBucketResult>");
    }

    private String signer(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null) {
            return null;
        }
        Matcher m = CREDENTIAL.matcher(authorization);
        if (!m.find()) {
            return null;
        }
        String access = m.group(1);
        return this.users.entrySet().stream().filter(e -> e.getValue().access().equals(access))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    /** Le corps, débarrassé de l'encodage {@code aws-chunked} du SDK (signé ou non, avec trailers). */
    private static byte[] readBody(HttpExchange exchange) throws IOException {
        byte[] raw;
        try (InputStream in = exchange.getRequestBody()) {
            raw = in.readAllBytes();
        }
        String sha = String.valueOf(exchange.getRequestHeaders().getFirst("x-amz-content-sha256"));
        String encoding = String.valueOf(exchange.getRequestHeaders().getFirst("Content-Encoding"));
        if (!sha.startsWith("STREAMING") && !encoding.contains("aws-chunked")) {
            return raw;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        while (i < raw.length) {
            int eol = indexOf(raw, i);
            String header = new String(raw, i, eol - i, StandardCharsets.US_ASCII);
            int size = Integer.parseInt(header.split(";")[0].trim(), 16);
            i = eol + 2;
            if (size == 0) {
                break;
            }
            out.write(raw, i, size);
            i += size + 2;
        }
        return out.toByteArray();
    }

    private static int indexOf(byte[] raw, int from) {
        for (int i = from; i < raw.length - 1; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n') {
                return i;
            }
        }
        return raw.length;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> query = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return query;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            query.put(name, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return query;
    }

    private static void error(HttpExchange exchange, int status, String code) throws IOException {
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        send(exchange, status, xml("<Error><Code>" + code + "</Code><Message>" + code + "</Message></Error>"), "application/xml");
    }

    private static void send(HttpExchange exchange, int status, byte[] body, String contentType) throws IOException {
        if (contentType != null) {
            exchange.getResponseHeaders().add("Content-Type", contentType);
        }
        if (body == null || body.length == 0) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static byte[] xml(String content) {
        return ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + content).getBytes(StandardCharsets.UTF_8);
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
