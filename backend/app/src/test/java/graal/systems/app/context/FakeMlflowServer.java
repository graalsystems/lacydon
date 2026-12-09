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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Un serveur MLflow MINIMAL, en memoire, pour le test du proxy : les operations REST que le client
 * {@code mlflow} emploie pour {@code set_experiment}, {@code start_run}, {@code log_param},
 * {@code log_metric} et {@code log_artifact}, avec les codes d'erreur de MLflow
 * ({@code RESOURCE_DOES_NOT_EXIST} en 404, {@code RESOURCE_ALREADY_EXISTS} en 400).
 *
 * <p>Il ne filtre RIEN : {@code experiments/search} rend toutes les experiences, quel que soit le
 * filtre. C'est voulu — le test prouve que le tri de la reponse, cote proxy, suffit a lui seul.
 * Il note chaque requete recue (chemin, en-tete {@code Authorization}, corps) pour que le test
 * verifie ce que le proxy lui envoie.</p>
 */
final class FakeMlflowServer {

    record Received(String method, String path, String authorization, String tenantHeader, String body, String traceparent) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpServer server;
    private final AtomicInteger ids = new AtomicInteger(1);
    private final Map<String, ObjectNode> experiments = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> runs = new ConcurrentHashMap<>();
    private final Map<String, byte[]> artifacts = new ConcurrentHashMap<>();
    /** Le registre de modeles : modeles enregistres par nom, versions par nom de modele. */
    private final Map<String, ObjectNode> models = new ConcurrentHashMap<>();
    private final Map<String, List<ObjectNode>> versions = new ConcurrentHashMap<>();
    /** L'historique des métriques, par {@code <run>/<clé>}. */
    private final Map<String, List<ObjectNode>> history = new ConcurrentHashMap<>();
    final List<Received> received = new CopyOnWriteArrayList<>();

    FakeMlflowServer() {
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        this.server.createContext("/", this::handle);
        this.server.start();
        // L'experience « Default » (id 0) d'un vrai serveur : elle n'appartient a aucun projet.
        ObjectNode byDefault = JSON.createObjectNode();
        byDefault.put("experiment_id", "0").put("name", "Default").put("artifact_location", "mlflow-artifacts:/0")
                .put("lifecycle_stage", "active");
        byDefault.putArray("tags");
        this.experiments.put("0", byDefault);
    }

    String url() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    /** Une experience posee directement (hors proxy), avec les tags donnes. */
    String seedExperiment(String name, Map<String, String> tags) {
        String id = String.valueOf(this.ids.getAndIncrement());
        ObjectNode experiment = JSON.createObjectNode();
        experiment.put("experiment_id", id).put("name", name).put("artifact_location", "mlflow-artifacts:/" + id)
                .put("lifecycle_stage", "active");
        ArrayNode array = experiment.putArray("tags");
        tags.forEach((k, v) -> array.addObject().put("key", k).put("value", v));
        this.experiments.put(id, experiment);
        return id;
    }

    ObjectNode experiment(String id) {
        return this.experiments.get(id);
    }

    ObjectNode run(String id) {
        return this.runs.get(id);
    }

    void stop() {
        this.server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            URI uri = exchange.getRequestURI();
            String path = uri.getPath();
            this.received.add(new Received(exchange.getRequestMethod(), path,
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("X-Tenant"),
                    new String(body, StandardCharsets.UTF_8),
                    exchange.getRequestHeaders().getFirst("traceparent")));
            Map<String, String> query = query(uri.getRawQuery());
            String method = exchange.getRequestMethod();
            if (path.startsWith("/api/2.0/mlflow-artifacts/artifacts/")) {
                String key = path.substring("/api/2.0/mlflow-artifacts/artifacts/".length());
                if (method.equals("PUT")) {
                    this.artifacts.put(key, body);
                    reply(exchange, 200, JSON.createObjectNode());
                } else if (this.artifacts.containsKey(key)) {
                    byte[] content = this.artifacts.get(key);
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, content.length);
                    exchange.getResponseBody().write(content);
                } else {
                    error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "no artifact " + key);
                }
                return;
            }
            if (path.equals("/api/2.0/mlflow-artifacts/artifacts") && method.equals("GET")) {
                reply(exchange, 200, listArtifacts(query.getOrDefault("path", "")));
                return;
            }
            JsonNode json = body.length == 0 ? JSON.createObjectNode() : JSON.readTree(body);
            if (path.startsWith("/api/2.0/mlflow/registered-models/") || path.startsWith("/api/2.0/mlflow/model-versions/")) {
                registry(exchange, method, path.substring("/api/2.0/mlflow/".length()), query, json);
                return;
            }
            switch (method + " " + path) {
                case "POST /api/2.0/mlflow/experiments/create" -> {
                    String name = json.get("name").asString();
                    if (this.experiments.values().stream().anyMatch(e -> e.get("name").asString().equals(name))) {
                        error(exchange, 400, "RESOURCE_ALREADY_EXISTS", "Experiment '" + name + "' already exists.");
                        return;
                    }
                    String id = String.valueOf(this.ids.getAndIncrement());
                    ObjectNode experiment = JSON.createObjectNode();
                    experiment.put("experiment_id", id).put("name", name).put("artifact_location", "mlflow-artifacts:/" + id)
                            .put("lifecycle_stage", "active");
                    experiment.set("tags", json.has("tags") ? json.get("tags") : JSON.createArrayNode());
                    this.experiments.put(id, experiment);
                    reply(exchange, 200, JSON.createObjectNode().put("experiment_id", id));
                }
                case "GET /api/2.0/mlflow/experiments/get" -> {
                    ObjectNode experiment = this.experiments.get(query.get("experiment_id"));
                    if (experiment == null) {
                        error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Could not find experiment with ID " + query.get("experiment_id"));
                    } else {
                        reply(exchange, 200, wrap("experiment", experiment));
                    }
                }
                case "GET /api/2.0/mlflow/experiments/get-by-name" -> {
                    String name = query.get("experiment_name");
                    ObjectNode experiment = this.experiments.values().stream()
                            .filter(e -> e.get("name").asString().equals(name)).findFirst().orElse(null);
                    if (experiment == null) {
                        error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Could not find experiment with name '" + name + "'");
                    } else {
                        reply(exchange, 200, wrap("experiment", experiment));
                    }
                }
                case "POST /api/2.0/mlflow/experiments/search" -> {
                    ObjectNode response = JSON.createObjectNode();
                    ArrayNode all = response.putArray("experiments");
                    this.experiments.values().forEach(e -> all.add(e.deepCopy()));
                    reply(exchange, 200, response);
                }
                case "POST /api/2.0/mlflow/experiments/set-experiment-tag" -> {
                    ObjectNode experiment = this.experiments.get(json.get("experiment_id").asString());
                    removeTag((ArrayNode) experiment.get("tags"), json.get("key").asString());
                    ((ArrayNode) experiment.get("tags")).addObject()
                            .put("key", json.get("key").asString()).put("value", json.get("value").asString());
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/runs/create" -> {
                    String experimentId = json.get("experiment_id").asString();
                    String id = "run" + this.ids.getAndIncrement();
                    ObjectNode run = JSON.createObjectNode();
                    ObjectNode info = run.putObject("info");
                    info.put("run_id", id).put("run_uuid", id).put("experiment_id", experimentId)
                            .put("artifact_uri", "mlflow-artifacts:/" + experimentId + "/" + id + "/artifacts")
                            .put("status", "RUNNING").put("start_time", json.path("start_time").asLong(System.currentTimeMillis()))
                            .put("run_name", json.path("run_name").asString("run-" + id)).put("lifecycle_stage", "active");
                    ObjectNode data = run.putObject("data");
                    data.putArray("params");
                    data.putArray("metrics");
                    data.set("tags", json.has("tags") ? json.get("tags").deepCopy() : JSON.createArrayNode());
                    this.runs.put(id, run);
                    reply(exchange, 200, wrap("run", run));
                }
                case "GET /api/2.0/mlflow/runs/get" -> {
                    ObjectNode run = this.runs.get(query.getOrDefault("run_id", query.get("run_uuid")));
                    if (run == null) {
                        error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Run not found");
                    } else {
                        reply(exchange, 200, wrap("run", run));
                    }
                }
                case "POST /api/2.0/mlflow/runs/log-parameter" -> {
                    ObjectNode run = this.runs.get(json.get("run_id").asString());
                    ((ArrayNode) run.get("data").get("params")).addObject()
                            .put("key", json.get("key").asString()).put("value", json.get("value").asString());
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/runs/log-metric" -> {
                    ObjectNode run = this.runs.get(json.get("run_id").asString());
                    ObjectNode metric = JSON.createObjectNode().put("key", json.get("key").asString()).put("value", json.get("value").asDouble())
                            .put("timestamp", json.path("timestamp").asLong(0)).put("step", json.path("step").asLong(0));
                    this.history.computeIfAbsent(run.get("info").get("run_id").asString() + "/" + metric.get("key").asString(),
                            k -> new CopyOnWriteArrayList<>()).add(metric);
                    ArrayNode metrics = (ArrayNode) run.get("data").get("metrics");
                    for (int i = metrics.size() - 1; i >= 0; i--) {
                        if (metric.get("key").asString().equals(metrics.get(i).get("key").asString())) {
                            metrics.remove(i);
                        }
                    }
                    metrics.add(metric);
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "GET /api/2.0/mlflow/metrics/get-history" -> {
                    ObjectNode response = JSON.createObjectNode();
                    ArrayNode metrics = response.putArray("metrics");
                    this.history.getOrDefault(query.get("run_id") + "/" + query.get("metric_key"), List.of()).forEach(metrics::add);
                    reply(exchange, 200, response);
                }
                case "POST /api/2.0/mlflow/runs/search" -> {
                    ObjectNode response = JSON.createObjectNode();
                    ArrayNode all = response.putArray("runs");
                    List<String> wanted = new java.util.ArrayList<>();
                    json.path("experiment_ids").forEach(e -> wanted.add(e.asString()));
                    this.runs.values().stream()
                            .filter(r -> wanted.contains(r.get("info").get("experiment_id").asString()))
                            .filter(r -> !"deleted".equals(r.get("info").path("lifecycle_stage").asString("")))
                            .forEach(r -> all.add(r.deepCopy()));
                    reply(exchange, 200, response);
                }
                case "POST /api/2.0/mlflow/runs/update" -> {
                    ObjectNode info = (ObjectNode) this.runs.get(json.get("run_id").asString()).get("info");
                    if (json.has("status")) {
                        info.put("status", json.get("status").asString());
                    }
                    if (json.has("end_time")) {
                        info.put("end_time", json.get("end_time").asLong());
                    }
                    if (json.has("run_name")) {
                        info.put("run_name", json.get("run_name").asString());
                    }
                    reply(exchange, 200, JSON.createObjectNode().set("run_info", info.deepCopy()));
                }
                case "POST /api/2.0/mlflow/runs/set-tag", "POST /api/2.0/mlflow/runs/delete-tag" -> {
                    ArrayNode tags = (ArrayNode) this.runs.get(json.get("run_id").asString()).get("data").get("tags");
                    removeTag(tags, json.get("key").asString());
                    if (path.endsWith("set-tag")) {
                        tags.addObject().put("key", json.get("key").asString()).put("value", json.get("value").asString());
                    }
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/runs/delete" -> {
                    ((ObjectNode) this.runs.get(json.get("run_id").asString()).get("info")).put("lifecycle_stage", "deleted");
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/experiments/update" -> {
                    this.experiments.get(json.get("experiment_id").asString()).put("name", json.get("new_name").asString());
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/experiments/delete" -> {
                    this.experiments.get(json.get("experiment_id").asString()).put("lifecycle_stage", "deleted");
                    reply(exchange, 200, JSON.createObjectNode());
                }
                case "POST /api/2.0/mlflow/experiments/delete-experiment-tag" -> {
                    removeTag((ArrayNode) this.experiments.get(json.get("experiment_id").asString()).get("tags"), json.get("key").asString());
                    reply(exchange, 200, JSON.createObjectNode());
                }
                default -> error(exchange, 404, "ENDPOINT_NOT_FOUND", method + " " + path);
            }
        }
    }

    ObjectNode registeredModel(String name) {
        return this.models.get(name);
    }

    /** Un artefact pose directement (hors proxy). */
    void seedArtifact(String path, byte[] content) {
        this.artifacts.put(path, content);
    }

    private ObjectNode listArtifacts(String root) {
        String prefix = root.isEmpty() ? "" : root + "/";
        Map<String, ObjectNode> children = new java.util.TreeMap<>();
        for (Map.Entry<String, byte[]> entry : this.artifacts.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            String rest = entry.getKey().substring(prefix.length());
            int slash = rest.indexOf('/');
            ObjectNode child = JSON.createObjectNode();
            if (slash < 0) {
                child.put("path", rest).put("is_dir", false).put("file_size", entry.getValue().length);
                children.put(rest, child);
            } else {
                String dir = rest.substring(0, slash);
                child.put("path", dir).put("is_dir", true);
                children.putIfAbsent(dir, child);
            }
        }
        ObjectNode response = JSON.createObjectNode();
        if (!children.isEmpty()) {
            ArrayNode files = response.putArray("files");
            children.values().forEach(files::add);
        }
        return response;
    }

    private void registry(HttpExchange exchange, String method, String op, Map<String, String> query, JsonNode json) throws IOException {
        String name = json.has("name") ? json.get("name").asString() : query.get("name");
        long now = System.currentTimeMillis();
        switch (method + " " + op) {
            case "POST registered-models/create" -> {
                if (this.models.containsKey(name)) {
                    error(exchange, 400, "RESOURCE_ALREADY_EXISTS", "Registered Model (name=" + name + ") already exists.");
                    return;
                }
                ObjectNode model = JSON.createObjectNode();
                model.put("name", name).put("creation_timestamp", now).put("last_updated_timestamp", now);
                if (json.has("description")) {
                    model.put("description", json.get("description").asString());
                }
                model.set("tags", json.has("tags") ? json.get("tags").deepCopy() : JSON.createArrayNode());
                this.models.put(name, model);
                this.versions.put(name, new CopyOnWriteArrayList<>());
                reply(exchange, 200, wrap("registered_model", model));
            }
            case "GET registered-models/get" -> {
                ObjectNode model = this.models.get(name);
                if (model == null) {
                    error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Registered Model with name=" + name + " not found");
                } else {
                    reply(exchange, 200, wrap("registered_model", model));
                }
            }
            case "GET registered-models/search" -> {
                ObjectNode response = JSON.createObjectNode();
                ArrayNode all = response.putArray("registered_models");
                String filter = query.getOrDefault("filter", "");
                this.models.values().stream().filter(m -> matches(m, filter)).forEach(m -> all.add(m.deepCopy()));
                reply(exchange, 200, response);
            }
            case "PATCH registered-models/update" -> {
                ObjectNode model = this.models.get(name);
                if (missing(exchange, model, name)) {
                    return;
                }
                model.put("description", json.path("description").asString("")).put("last_updated_timestamp", now);
                reply(exchange, 200, wrap("registered_model", model));
            }
            case "POST registered-models/rename" -> {
                ObjectNode model = this.models.remove(name);
                if (missing(exchange, model, name)) {
                    return;
                }
                String newName = json.get("new_name").asString();
                model.put("name", newName);
                this.models.put(newName, model);
                List<ObjectNode> moved = this.versions.remove(name);
                moved.forEach(v -> v.put("name", newName));
                this.versions.put(newName, moved);
                reply(exchange, 200, wrap("registered_model", model));
            }
            case "POST registered-models/set-tag" -> {
                ObjectNode model = this.models.get(name);
                if (missing(exchange, model, name)) {
                    return;
                }
                setTag((ArrayNode) model.get("tags"), json.get("key").asString(), json.get("value").asString());
                reply(exchange, 200, JSON.createObjectNode());
            }
            case "DELETE registered-models/delete-tag" -> {
                ObjectNode model = this.models.get(name);
                if (missing(exchange, model, name)) {
                    return;
                }
                removeTag((ArrayNode) model.get("tags"), json.get("key").asString());
                reply(exchange, 200, JSON.createObjectNode());
            }
            case "DELETE registered-models/delete" -> {
                if (missing(exchange, this.models.remove(name), name)) {
                    return;
                }
                this.versions.remove(name);
                reply(exchange, 200, JSON.createObjectNode());
            }
            case "POST registered-models/alias", "DELETE registered-models/alias" -> {
                ObjectNode model = this.models.get(name);
                if (missing(exchange, model, name)) {
                    return;
                }
                ArrayNode aliases = model.has("aliases") ? (ArrayNode) model.get("aliases") : model.putArray("aliases");
                String alias = json.get("alias").asString();
                for (int i = aliases.size() - 1; i >= 0; i--) {
                    if (alias.equals(aliases.get(i).get("alias").asString())) {
                        aliases.remove(i);
                    }
                }
                if (method.equals("POST")) {
                    aliases.addObject().put("alias", alias).put("version", json.get("version").asString());
                }
                reply(exchange, 200, JSON.createObjectNode());
            }
            case "POST model-versions/create" -> {
                List<ObjectNode> list = this.versions.get(name);
                if (list == null) {
                    error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Registered Model with name=" + name + " not found");
                    return;
                }
                ObjectNode version = JSON.createObjectNode();
                version.put("name", name).put("version", String.valueOf(list.size() + 1))
                        .put("creation_timestamp", now).put("last_updated_timestamp", now)
                        .put("current_stage", "None").put("description", json.path("description").asString(""))
                        .put("source", json.get("source").asString()).put("run_id", json.path("run_id").asString(""))
                        .put("status", "READY");
                version.set("tags", json.has("tags") ? json.get("tags").deepCopy() : JSON.createArrayNode());
                list.add(version);
                reply(exchange, 200, wrap("model_version", version));
            }
            case "GET model-versions/get" -> {
                ObjectNode version = version(name, query.get("version"));
                if (version == null) {
                    error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Model Version (name=" + name + ", version=" + query.get("version") + ") not found");
                    return;
                }
                ObjectNode copy = version.deepCopy();
                ArrayNode aliases = copy.putArray("aliases");
                ObjectNode model = this.models.get(name);
                if (model != null && model.has("aliases")) {
                    model.get("aliases").forEach(a -> {
                        if (a.get("version").asString().equals(version.get("version").asString())) {
                            aliases.add(a.get("alias").asString());
                        }
                    });
                }
                reply(exchange, 200, wrap("model_version", copy));
            }
            case "GET model-versions/search" -> {
                ObjectNode response = JSON.createObjectNode();
                ArrayNode all = response.putArray("model_versions");
                String filter = query.getOrDefault("filter", "");
                this.versions.values().forEach(list -> list.stream().filter(v -> matches(v, filter)).forEach(v -> all.add(v.deepCopy())));
                reply(exchange, 200, response);
            }
            case "PATCH model-versions/update", "POST model-versions/transition-stage", "POST model-versions/set-tag",
                 "DELETE model-versions/delete-tag", "DELETE model-versions/delete" -> {
                ObjectNode version = version(name, json.path("version").asString(null));
                if (version == null) {
                    error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Model Version not found");
                    return;
                }
                switch (op) {
                    case "model-versions/update" -> version.put("description", json.path("description").asString(""));
                    case "model-versions/transition-stage" -> version.put("current_stage", json.get("stage").asString());
                    case "model-versions/set-tag" -> setTag((ArrayNode) version.get("tags"), json.get("key").asString(), json.get("value").asString());
                    case "model-versions/delete-tag" -> removeTag((ArrayNode) version.get("tags"), json.get("key").asString());
                    default -> this.versions.get(name).remove(version);
                }
                version.put("last_updated_timestamp", now);
                reply(exchange, 200, wrap("model_version", version));
            }
            default -> error(exchange, 404, "ENDPOINT_NOT_FOUND", method + " " + op);
        }
    }

    private ObjectNode version(String name, String number) {
        List<ObjectNode> list = name == null ? null : this.versions.get(name);
        return list == null || number == null ? null
                : list.stream().filter(v -> number.equals(v.get("version").asString())).findFirst().orElse(null);
    }

    private static boolean missing(HttpExchange exchange, ObjectNode node, String name) throws IOException {
        if (node == null) {
            error(exchange, 404, "RESOURCE_DOES_NOT_EXIST", "Registered Model with name=" + name + " not found");
            return true;
        }
        return false;
    }

    private static void setTag(ArrayNode tags, String key, String value) {
        removeTag(tags, key);
        tags.addObject().put("key", key).put("value", value);
    }

    private static void removeTag(ArrayNode tags, String key) {
        for (int i = tags.size() - 1; i >= 0; i--) {
            if (key.equals(tags.get(i).get("key").asString())) {
                tags.remove(i);
            }
        }
    }

    /** Le sous-ensemble du langage de filtre de MLflow qu'emploie graal-api : conjonctions de {@code name =}, {@code name LIKE 'x%'}, {@code tags.`k` =}. */
    private static boolean matches(ObjectNode node, String filter) {
        if (filter == null || filter.isBlank()) {
            return true;
        }
        for (String clause : filter.split("(?i)\\s+AND\\s+")) {
            java.util.regex.Matcher like = java.util.regex.Pattern.compile("(?i)^\\s*name\\s+LIKE\\s+'(.*)'\\s*$").matcher(clause);
            java.util.regex.Matcher equal = java.util.regex.Pattern.compile("(?i)^\\s*name\\s*=\\s*'(.*)'\\s*$").matcher(clause);
            java.util.regex.Matcher tag = java.util.regex.Pattern.compile("^\\s*tags\\.`([^`]+)`\\s*=\\s*'(.*)'\\s*$").matcher(clause);
            String name = node.get("name").asString();
            if (like.matches()) {
                String pattern = like.group(1).replace("''", "'");
                if (!(pattern.endsWith("%") ? name.startsWith(pattern.substring(0, pattern.length() - 1)) : name.equals(pattern))) {
                    return false;
                }
            } else if (equal.matches()) {
                if (!name.equals(equal.group(1).replace("''", "'"))) {
                    return false;
                }
            } else if (tag.matches()) {
                boolean found = false;
                for (JsonNode t : node.get("tags")) {
                    found |= tag.group(1).equals(t.get("key").asString()) && tag.group(2).replace("''", "'").equals(t.get("value").asString());
                }
                if (!found) {
                    return false;
                }
            } else {
                throw new IllegalArgumentException("filtre non compris par le faux MLflow : " + clause);
            }
        }
        return true;
    }

    private static ObjectNode wrap(String field, ObjectNode value) {
        ObjectNode response = JSON.createObjectNode();
        response.set(field, value.deepCopy());
        return response;
    }

    private static void error(HttpExchange exchange, int status, String code, String message) throws IOException {
        reply(exchange, status, JSON.createObjectNode().put("error_code", code).put("message", message));
    }

    private static void reply(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> values = new ConcurrentHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return values;
        }
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            values.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return values;
    }
}
