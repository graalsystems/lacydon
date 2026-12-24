package graal.systems.app.context;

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
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A DETERMINISTIC fake OpenAI-compatible server, for the gateway tests (ADR 0080):
 * {@code POST /v1/chat/completions} (with or without SSE stream), {@code POST /v1/embeddings},
 * {@code GET /v1/models}. It keeps every body received ({@link #requests()}): that is how a test
 * proves what the model SAW (a masked IBAN, the upstream model name).
 *
 * <ul>
 *   <li>chat response: that of {@link #respondWith} if set, otherwise "Simulated response:"
 *       followed by the last user message;</li>
 *   <li>model {@code outage}: 500;</li>
 *   <li>vectors: a bag of words hashed over {@value #DIMENSION} dimensions, normalized — two texts
 *       that share words are close, which is enough for a search test.</li>
 * </ul>
 */
public final class FakeLlmServer {

    public static final int DIMENSION = 16;
    public static final String CHAT_MODEL = "model-test";
    public static final String EMBEDDING_MODEL = "vectors-test";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static FakeLlmServer instance;

    private final HttpServer server;
    private final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
    /**
     * The {@code traceparent} header of each request received ({@code ""} if missing): a third party never
     *     receives it.
     */
    private final List<String> traceparents = new CopyOnWriteArrayList<>();
    private volatile Function<Map<String, Object>, String> responder;

    private FakeLlmServer() {
        try {
            this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        this.server.createContext("/v1/chat/completions", this::chat);
        this.server.createContext("/v1/embeddings", this::embeddings);
        this.server.createContext("/v1/models", this::models);
        this.server.start();
    }

    public static synchronized FakeLlmServer get() {
        if (instance == null) {
            instance = new FakeLlmServer();
        }
        return instance;
    }

    public String baseUrl() {
        return "http://" + this.server.getAddress().getAddress().getHostAddress() + ":" + this.server.getAddress().getPort() + "/v1";
    }

    /** The bodies received, in order. */
    public List<String> traceparents() {
        return this.traceparents;
    }

    public List<Map<String, Object>> requests() {
        return this.requests;
    }

    public Map<String, Object> lastRequest() {
        return this.requests.isEmpty() ? Map.of() : this.requests.getLast();
    }

    /** The response of the next completions ({@code null}: the default response). */
    public void respondWith(Function<Map<String, Object>, String> responder) {
        this.responder = responder;
    }

    public void reset() {
        this.requests.clear();
        this.responder = null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(HttpExchange exchange) throws IOException {
        Map<String, Object> body = JSON.readValue(exchange.getRequestBody().readAllBytes(), LinkedHashMap.class);
        this.requests.add(body);
        String traceparent = exchange.getRequestHeaders().getFirst("traceparent");
        this.traceparents.add(traceparent == null ? "" : traceparent);
        return body;
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @SuppressWarnings("unchecked")
    private void chat(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, Object> body = read(exchange);
            if ("outage".equals(body.get("model"))) {
                send(exchange, 500, Map.of("error", Map.of("message", "simulated outage")));
                return;
            }
            String last = "";
            int promptChars = 0;
            for (Object m : (List<Object>) body.getOrDefault("messages", List.of())) {
                Object content = ((Map<String, Object>) m).get("content");
                String text = content instanceof String s ? s : String.valueOf(content);
                promptChars += text.length();
                if ("user".equals(((Map<String, Object>) m).get("role"))) {
                    last = text;
                }
            }
            Function<Map<String, Object>, String> r = this.responder;
            String answer = r != null ? r.apply(body) : "Simulated response: " + last;
            int prompt = promptChars / 4 + 1;
            int completion = answer.length() / 4 + 1;
            if (Boolean.TRUE.equals(body.get("stream"))) {
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    int half = answer.length() / 2;
                    for (String part : new String[]{answer.substring(0, half), answer.substring(half)}) {
                        Map<String, Object> chunk = Map.of("id", "chatcmpl-test", "object", "chat.completion.chunk", "model", body.get("model"),
                                "choices", List.of(Map.of("index", 0, "delta", Map.of("content", part))));
                        out.write(("data: " + JSON.writeValueAsString(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    Map<String, Object> usage = Map.of("id", "chatcmpl-test", "object", "chat.completion.chunk", "model", body.get("model"),
                            "choices", List.of(), "usage", Map.of("prompt_tokens", prompt, "completion_tokens", completion, "total_tokens", prompt + completion));
                    out.write(("data: " + JSON.writeValueAsString(usage) + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("id", "chatcmpl-test");
            response.put("object", "chat.completion");
            response.put("created", 1_700_000_000);
            response.put("model", body.get("model"));
            response.put("choices", List.of(Map.of("index", 0, "finish_reason", "stop",
                    "message", Map.of("role", "assistant", "content", answer))));
            response.put("usage", Map.of("prompt_tokens", prompt, "completion_tokens", completion, "total_tokens", prompt + completion));
            send(exchange, 200, response);
        }
    }

    @SuppressWarnings("unchecked")
    private void embeddings(HttpExchange exchange) throws IOException {
        try (exchange) {
            Map<String, Object> body = read(exchange);
            Object input = body.get("input");
            List<String> inputs = input instanceof List<?> l ? (List<String>) l : List.of(String.valueOf(input));
            List<Map<String, Object>> data = new ArrayList<>();
            int tokens = 0;
            for (int i = 0; i < inputs.size(); i++) {
                data.add(Map.of("object", "embedding", "index", i, "embedding", vector(inputs.get(i))));
                tokens += inputs.get(i).length() / 4 + 1;
            }
            send(exchange, 200, Map.of("object", "list", "model", body.get("model"), "data", data,
                    "usage", Map.of("prompt_tokens", tokens, "total_tokens", tokens)));
        }
    }

    private void models(HttpExchange exchange) throws IOException {
        try (exchange) {
            send(exchange, 200, Map.of("object", "list", "data", List.of(
                    Map.of("id", CHAT_MODEL, "object", "model"), Map.of("id", EMBEDDING_MODEL, "object", "model"))));
        }
    }

    /** Hashed bag of words, normalized: deterministic, and close for two texts that share words. */
    public static List<Double> vector(String text) {
        double[] v = new double[DIMENSION];
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.length() < 3) {
                continue;
            }
            v[Math.floorMod(word.hashCode(), DIMENSION)] += 1.0;
        }
        double norm = 0;
        for (double x : v) {
            norm += x * x;
        }
        norm = Math.sqrt(norm);
        List<Double> out = new ArrayList<>();
        for (double x : v) {
            out.add(norm == 0 ? 0.0 : x / norm);
        }
        return out;
    }
}
