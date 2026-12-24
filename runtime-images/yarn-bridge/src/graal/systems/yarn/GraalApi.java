// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * The bridge’s calls to graal-api, under {@code /yarn/v1/**} (outside the {@code /api/v1} contract, like
 * {@code /iceberg/**}). Each call carries the bridge token of THE USER ({@code Authorization:
 * GraalYarn <token>}): graal-api verifies it and acts under the identity it names, with that identity’s
 * assignments only. The bridge has NO credential of its own towards graal-api, nor any Kubernetes permission.
 */
public final class GraalApi {

    static final ObjectMapper JSON = new ObjectMapper();

    private final String base;
    private final HttpClient http;

    public GraalApi(String base) {
        this.base = base.replaceAll("/+$", "");
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** A response: the HTTP code and the JSON body (or null). */
    public static final class Reply {
        public final int status;
        public final JsonNode body;

        Reply(int status, JsonNode body) {
            this.status = status;
            this.body = body;
        }

        public String message() {
            if (this.body != null && this.body.hasNonNull("message")) {
                return this.body.get("message").asText();
            }
            return "HTTP " + this.status;
        }
    }

    private Reply send(String token, String method, String path, JsonNode body) throws IOException {
        return send(token, null, method, path, body);
    }

    /** {@code nmToken} non-null: call on behalf of ONE application (application HMAC token), without a client token. */
    private Reply send(String token, String nmToken, String method, String path, JsonNode body) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(this.base + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json");
        if (nmToken != null) {
            b.header("X-Graal-NM-Token", nmToken);
        } else {
            b.header("Authorization", "GraalYarn " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            HttpResponse<String> r = this.http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode n = null;
            if (r.body() != null && !r.body().isBlank()) {
                try {
                    n = JSON.readTree(r.body());
                } catch (IOException e) {
                    n = null;
                }
            }
            return new Reply(r.statusCode(), n);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("call to graal-api interrupted", e);
        }
    }

    public Reply submit(String token, ObjectNode application) throws IOException {
        return send(token, "POST", "/yarn/v1/applications", application);
    }

    public Reply report(String token, String applicationId) throws IOException {
        return send(token, "GET", "/yarn/v1/applications/" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8), null);
    }

    public Reply list(String token) throws IOException {
        return send(token, "GET", "/yarn/v1/applications", null);
    }

    /** Distributed mode: one more pod per container requested by the ApplicationMaster (ADR 0054, phase 2). */
    public Reply containers(String nmToken, String applicationId, ObjectNode body) throws IOException {
        return send(null, nmToken, "POST", "/yarn/v1/applications/" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8)
                + "/containers", body);
    }

    public Reply loadState(String nmToken, String applicationId) throws IOException {
        return send(null, nmToken, "GET", "/yarn/v1/applications/" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8)
                + "/state", null);
    }

    public Reply saveState(String nmToken, String applicationId, String state) throws IOException {
        ObjectNode body = JSON.createObjectNode();
        body.put("state", state);
        return send(null, nmToken, "PUT", "/yarn/v1/applications/" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8)
                + "/state", body);
    }

    public Reply kill(String token, String applicationId) throws IOException {
        return send(token, "POST", "/yarn/v1/applications/" + URLEncoder.encode(applicationId, StandardCharsets.UTF_8) + "/kill", null);
    }
}
