// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning.steps;

import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.DataConnection;
import graal.systems.system.OpenedConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The HTTP client of workflow steps (ADR 0102). A destination is a project connection (its base URL and secret ; the
 * CIDRs of {@code graal.connections.allowed-cidrs} are reachable, as for the connection probes) or a PUBLIC url
 * ({@link DestinationPolicy#STRICT}). No redirect is followed ; at most {@value #MAX_READ} bytes are read and
 * {@value #MAX_KEPT} kept in the outputs.
 */
@Component
public class WorkflowHttp {

    static final int MAX_READ = 1024 * 1024;
    public static final int MAX_KEPT = 64 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DestinationPolicy connections = DestinationPolicy.STRICT;
    private DestinationPolicy.Resolver resolver = DestinationPolicy.DNS;

    @Value("${graal.connections.allowed-cidrs:}")
    public void setAllowedCidrs(String cidrs) {
        this.connections = DestinationPolicy.of(cidrs);
    }

    /** Tests : a fixed name resolution. */
    public void setResolver(DestinationPolicy.Resolver resolver) {
        this.resolver = resolver;
    }

    /** The answer of a call : status, content type, body (parsed JSON when it is JSON, else text). */
    public record Reply(int status, String contentType, Object body, boolean truncated) {

        public Map<String, Object> asOutputs() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", this.status);
            if (this.contentType != null) {
                out.put("headers", Map.of("content-type", this.contentType));
            }
            out.put("body", keep(this.body));
            if (this.truncated) {
                out.put("truncated", true);
            }
            return out;
        }

        /** The {@code response} root of a condition. */
        public Map<String, Object> asResponse() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", java.math.BigDecimal.valueOf(this.status));
            out.put("body", this.body);
            out.put("headers", this.contentType == null ? Map.of() : Map.of("content-type", this.contentType));
            return out;
        }

        public boolean ok() {
            return this.status >= 200 && this.status < 300;
        }
    }

    /** A request : connection or url, method, path, query, headers, body. */
    public record Request(OpenedConnection connection, String url, String method, String path, Map<String, String> query,
                          Map<String, String> headers, String body, String contentType, Duration timeout) {
    }

    /**
     * The calls of workflow steps get their OWN bounded pool (revue sécurité du 2026-11-03) : slow destinations chosen by
     * a tenant saturate it, never the {@code boundedElastic} that the rest of graal-api blocks on (S3, Kubernetes, vault).
     * A Reactor timeout interrupts the worker, which unblocks the response stream of the JDK client.
     */
    private static final reactor.core.scheduler.Scheduler CALLS = reactor.core.scheduler.Schedulers.newBoundedElastic(
            32, 10_000, "workflow-step-calls", 60, true);

    public Mono<Reply> call(Request request) {
        return Mono.fromCallable(() -> send(request)).subscribeOn(CALLS);
    }

    /** A JSON request to a connection, the body serialized. */
    public Mono<Reply> json(OpenedConnection connection, String method, String path, Object body, Duration timeout) {
        String text = body == null ? null : JSON.writeValueAsString(body);
        return call(new Request(connection, null, method, path, null, null, text, "application/json", timeout));
    }

    /** Annule un appel arrivé à son échéance : un délai par lecture ne borne pas un corps servi au compte-gouttes. */
    private static final java.util.concurrent.ScheduledExecutorService DEADLINES = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("workflow-step-deadlines").factory());
    private static final java.util.Set<Integer> PUBLIC_PORTS = java.util.Set.of(-1, 80, 443);

    /** Tests seulement : la boucle locale d'un faux serveur, jamais permise autrement. */
    private boolean loopbackForTests;

    void permitLoopbackForTests() {
        this.loopbackForTests = true;
    }

    /** Une destination contrôlée : l'URI et les adresses RÉSOLUES une fois, celles où la connexion ira. */
    record Target(URI uri, java.net.InetAddress[] addresses) {
    }

    Reply send(Request request) throws IOException, InterruptedException {
        Target target = target(request);
        String method = request.method() == null ? "GET" : request.method().toUpperCase(Locale.ROOT);
        Duration timeout = request.timeout() == null ? Duration.ofSeconds(60) : request.timeout();
        org.apache.hc.core5.util.Timeout perRead = org.apache.hc.core5.util.Timeout.of(timeout);
        String host = target.uri().getHost();
        // La connexion ne résout RIEN : elle va aux adresses contrôlées (pas de seconde résolution, pas de rebinding DNS).
        var connections = org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new org.apache.hc.client5.http.impl.InMemoryDnsResolver() {
                    @Override
                    public java.net.InetAddress[] resolve(String name) throws java.net.UnknownHostException {
                        if (!host.equalsIgnoreCase(name)) {
                            throw new java.net.UnknownHostException("destination refused: " + name);
                        }
                        return target.addresses().clone();
                    }
                })
                .setDefaultConnectionConfig(org.apache.hc.client5.http.config.ConnectionConfig.custom()
                        .setConnectTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(10)).setSocketTimeout(perRead).build())
                .build();
        org.apache.hc.client5.http.classic.methods.HttpUriRequestBase http =
                new org.apache.hc.client5.http.classic.methods.HttpUriRequestBase(method, target.uri());
        http.setHeader("Accept", "application/json, text/plain;q=0.9, */*;q=0.5");
        http.setHeader("User-Agent", "graal-workflow");
        if (request.body() != null && !"GET".equals(method) && !"HEAD".equals(method)) {
            http.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(request.body(),
                    org.apache.hc.core5.http.ContentType.parse(request.contentType() == null ? "application/json" : request.contentType())
                            .withCharset(StandardCharsets.UTF_8)));
        }
        if (request.headers() != null) {
            request.headers().forEach((name, value) -> {
                if (value != null) {
                    http.setHeader(name, value);
                }
            });
        }
        if (request.connection() != null) {
            authenticate(http, request.connection());
        }
        java.util.concurrent.ScheduledFuture<?> deadline = DEADLINES.schedule(http::cancel, timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        try (org.apache.hc.client5.http.impl.classic.CloseableHttpClient client = org.apache.hc.client5.http.impl.classic.HttpClients.custom()
                .setConnectionManager(connections)
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableAutomaticRetries()
                .setDefaultRequestConfig(org.apache.hc.client5.http.config.RequestConfig.custom()
                        .setConnectionRequestTimeout(perRead).setResponseTimeout(perRead).build())
                .build()) {
            return client.execute(http, response -> {
                byte[] bytes = new byte[0];
                boolean truncated = false;
                if (response.getEntity() != null) {
                    try (InputStream in = response.getEntity().getContent()) {
                        bytes = in.readNBytes(MAX_READ);
                        truncated = in.read() >= 0;
                    }
                }
                var header = response.getFirstHeader("Content-Type");
                return reply(response.getCode(), header == null ? null : header.getValue(), bytes, truncated);
            });
        } finally {
            deadline.cancel(false);
        }
    }

    private static Reply reply(int status, String contentType, byte[] bytes, boolean truncated) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        Object body = text;
        if (!truncated && !text.isBlank() && (contentType == null || contentType.contains("json") || text.strip().startsWith("{")
                || text.strip().startsWith("["))) {
            try {
                body = JSON.readValue(text, Object.class);
            } catch (RuntimeException e) {
                body = text;
            }
        }
        return new Reply(status, contentType, body, truncated);
    }

    private Target target(Request request) {
        String base;
        DestinationPolicy policy;
        if (request.connection() != null) {
            DataConnection c = request.connection().connection();
            if (!DataConnection.HTTP.equals(c.getType()) || c.getBaseUrl() == null) {
                throw new IllegalArgumentException("connection " + c.getId() + " is not an http connection");
            }
            if (c.oauth()) {
                // ADR 0112 : le jeton OAuth s'obtient dans un run ; une étape http est un appel PAR graal-api, qui ne le
                // demande pas (pas de sortie Internet générique). Refus nommé plutôt qu'un appel sans authentification.
                throw new IllegalArgumentException("connection " + c.getId() + " authenticates by " + c.getAuthType()
                        + ": a workflow http step does not obtain OAuth tokens (ADR 0112), bind the connection to a job instead");
            }
            base = c.getBaseUrl().replaceAll("/+$", "");
            String path = request.path() == null ? "" : request.path();
            if (!path.isEmpty() && !path.startsWith("/")) {
                path = "/" + path;
            }
            base = base + path;
            policy = this.connections;
        } else {
            base = request.url();
            policy = DestinationPolicy.STRICT;
        }
        URI uri;
        try {
            uri = URI.create(base + query(request.query(), base.contains("?")));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("unreadable URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("scheme refused: " + scheme);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("credentials in the URL refused");
        }
        // Une URL brute ne vise que les ports du web : l'IP de sortie de graal-api est partagée par tous les locataires.
        if (request.connection() == null && !PUBLIC_PORTS.contains(uri.getPort())) {
            throw new IllegalArgumentException("destination refused: a public url may only use ports 80 and 443");
        }
        String host = uri.getHost();
        java.net.InetAddress[] addresses;
        try {
            addresses = this.resolver.resolve(host == null ? "" : host.replaceAll("^\\[|]$", ""));
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("destination refused: host cannot be resolved");
        }
        java.net.InetAddress[] resolved = addresses;
        try {
            policy.check(host, name -> resolved);
        } catch (DestinationPolicy.RefusedDestinationException e) {
            if (!(this.loopbackForTests && java.util.Arrays.stream(resolved).allMatch(java.net.InetAddress::isLoopbackAddress))) {
                throw new IllegalArgumentException("destination refused: " + e.getMessage());
            }
        }
        for (java.net.InetAddress address : resolved) {
            if (!policy.allows(address) && !(this.loopbackForTests && address.isLoopbackAddress())) {
                throw new IllegalArgumentException("destination refused: host is not allowed");
            }
        }
        return new Target(uri, resolved);
    }

    private static String query(Map<String, String> query, boolean already) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(already ? "&" : "?");
        boolean first = true;
        for (Map.Entry<String, String> entry : query.entrySet()) {
            if (!first) {
                out.append('&');
            }
            first = false;
            out.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(entry.getValue() == null ? "" : entry.getValue(), StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    private static void authenticate(org.apache.hc.core5.http.HttpRequest request, OpenedConnection opened) {
        DataConnection c = opened.connection();
        String secret = opened.secret();
        switch (c.getAuthType() == null ? "none" : c.getAuthType()) {
            case "bearer" -> request.setHeader("Authorization", "Bearer " + secret);
            case "basic" -> request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (c.getUsername() + ":" + secret).getBytes(StandardCharsets.UTF_8)));
            case "header" -> request.setHeader(c.getAuthHeader(), secret);
            default -> {
            }
        }
    }

    private static final java.util.regex.Pattern SECRET_KEY = java.util.regex.Pattern.compile(
            "(?i).*(token|secret|password|passwd|authorization|api[-_]?key|credential|cookie|private[-_]?key).*");

    /**
     * Outputs with the values of secret-looking keys replaced by {@code ***} (revue sécurité du 2026-11-03) : a reader
     * of the workflow reads the outputs, not always the rights the call was made with (an OAuth token endpoint answers
     * {@code access_token}).
     */
    @SuppressWarnings("unchecked")
    public static Object redact(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                String key = String.valueOf(k);
                out.put(key, SECRET_KEY.matcher(key).matches() && v != null && !(v instanceof Boolean) ? "***" : redact(v));
            });
            return out;
        }
        if (value instanceof java.util.List<?> list) {
            return list.stream().map(WorkflowHttp::redact).toList();
        }
        return value;
    }

    /** A value small enough for the outputs : a body of more than {@value #MAX_KEPT} characters becomes its beginning. */
    public static Object keep(Object value) {
        if (value == null) {
            return null;
        }
        String text = value instanceof String s ? s : JSON.writeValueAsString(value);
        if (text.length() <= MAX_KEPT) {
            return value;
        }
        return Map.of("truncated", true, "text", text.substring(0, MAX_KEPT));
    }

    public static JsonMapper mapper() {
        return JSON;
    }
}
