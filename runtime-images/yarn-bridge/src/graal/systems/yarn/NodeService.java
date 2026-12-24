// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.hadoop.yarn.api.records.ContainerExitStatus;
import org.apache.hadoop.yarn.api.records.ContainerId;
import org.apache.hadoop.yarn.api.records.ContainerLaunchContext;
import org.apache.hadoop.yarn.api.records.ContainerState;
import org.apache.hadoop.yarn.api.records.ContainerStatus;
import org.apache.hadoop.yarn.api.records.FinalApplicationStatus;
import org.apache.hadoop.yarn.api.records.impl.pb.ContainerLaunchContextPBImpl;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * The endpoint of the emulated NodeManagers (ADR 0054, phase 2), over HTTP on port 8031 (cluster network
 * only): each pod of an application registers there, reads its work there (the {@code am} pod: the launch
 * context of the ApplicationMaster and its credentials, AMRMToken included) and reports there the end of its
 * containers. Authentication: the registration token of THE APPLICATION ({@code X-Graal-NM-Token},
 * HMAC of the bridge key, delivered to the pod by the Secret of its run) — a pod of one application acts only on it.
 *
 * <pre>
 *   POST /v1/nodes/{app}/{slot}/register  {"host", "port", "memory_mb", "vcores"}
 *   GET  /v1/nodes/{app}/{slot}/work      → {"action": "launch" | "wait" | "exit", …}
 *   POST /v1/nodes/{app}/{slot}/exit      {"container_id", "exit_code", "diagnostics"}
 * </pre>
 */
public final class NodeService {

    private static final Logger LOG = Logger.getLogger(NodeService.class.getName());
    private static volatile byte[] bridgeKey;

    private final SchedulerService.AmrmSecretManager amrm;
    private final String schedulerService;

    NodeService(byte[] key, SchedulerService.AmrmSecretManager amrm, String schedulerService) {
        bridgeKey = key;
        this.amrm = amrm;
        this.schedulerService = schedulerService;
    }

    static byte[] nmKeyBytes(YarnApp app) {
        return YarnKeys.nmKey(bridgeKey, app.id.toString()).getBytes(StandardCharsets.UTF_8);
    }

    public HttpServer start(String bindHost, int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindHost, port), 64);
        server.createContext("/v1/nodes/", this::handle);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "yarn-nodes");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        LOG.info("emulated NodeManagers endpoint listening on " + bindHost + ":" + port);
        return server;
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String[] parts = ex.getRequestURI().getPath().split("/");
            // ["", "v1", "nodes", app, slot, action]
            if (parts.length != 6 || bridgeKey == null) {
                reply(ex, 404, "{\"message\":\"unknown\"}");
                return;
            }
            String appId = parts[3];
            String slot = parts[4];
            String action = parts[5];
            String token = ex.getRequestHeaders().getFirst("X-Graal-NM-Token");
            if (!YarnKeys.same(token, YarnKeys.nmRegistrationToken(bridgeKey, appId)) || !slot.matches("am|c[0-9]{1,4}")) {
                reply(ex, 401, "{\"message\":\"invalid NodeManager token for this application\"}");
                return;
            }
            YarnApp app = YarnAppStore.get(appId);
            if (app == null) {
                // bridge restarted, or unknown application: the pod stops with a failure
                reply(ex, 410, "{\"message\":\"application unknown to the bridge (bridge restarted?)\",\"action\":\"exit\"}");
                return;
            }
            JsonNode body = "POST".equals(ex.getRequestMethod()) ? readJson(ex.getRequestBody()) : null;
            switch (action) {
                case "register": register(ex, app, slot, body); return;
                case "work": work(ex, app, slot); return;
                case "exit": exit(ex, app, slot, body); return;
                default: reply(ex, 404, "{\"message\":\"unknown action\"}");
            }
        } catch (RuntimeException e) {
            LOG.warning("NodeManagers endpoint: " + e);
            reply(ex, 500, "{\"message\":\"bridge error\"}");
        } finally {
            ex.close();
        }
    }

    private void register(HttpExchange ex, YarnApp app, String slot, JsonNode body) throws IOException {
        String host = body == null ? "" : body.path("host").asText("");
        if (!host.matches("[0-9a-fA-F:.]{3,64}")) {
            reply(ex, 400, "{\"message\":\"invalid pod address\"}");
            return;
        }
        int port = body.path("port").asInt(SchedulerService.NM_PORT);
        YarnApp.Node n = new YarnApp.Node(slot, host, port, body.path("memory_mb").asInt(0), body.path("vcores").asInt(1));
        synchronized (app) {
            YarnApp.Node old = app.nodes.putIfAbsent(slot, n);
            if (old != null) {
                old.lastSeen = System.currentTimeMillis();
                reply(ex, 200, "{\"registered\":true}");
                return;
            }
            app.pendingSlots.remove(slot);
            if (!"am".equals(slot)) {
                YarnApp.Ask ask = app.slotAsk.get(slot);
                Integer want = ask == null ? null : app.asks.get(ask);
                if (app.finished || want == null || want <= 0) {
                    // the request disappeared in the meantime: this pod has nothing to do
                    n.exitRequested = true;
                }
            }
        }
        LOG.info("Application " + app.id + ": NodeManager " + slot + " registered (" + host + ":" + port + ")");
        YarnAppStore.touch(app);
        reply(ex, 200, "{\"registered\":true}");
    }

    private void work(HttpExchange ex, YarnApp app, String slot) throws IOException {
        YarnApp.Node n = app.nodes.get(slot);
        if (n == null) {
            reply(ex, 409, "{\"message\":\"pod not registered\"}");
            return;
        }
        n.lastSeen = System.currentTimeMillis();
        ObjectNode out = GraalApi.JSON.createObjectNode();
        if ("am".equals(slot) && !app.amLaunched) {
            ContainerLaunchContext clc = app.context.getAMContainerSpec();
            ContainerId cid;
            synchronized (app) {
                cid = app.nextContainerId();
                n.container = cid;
                app.containerNodes.put(cid, n);
                app.amLaunched = true;
            }
            out.put("action", "launch");
            out.put("container_id", cid.toString());
            out.put("user", app.user);
            out.put("application_id", app.id.toString());
            out.put("submit_time", app.submitTime);
            out.put("max_attempts", 1);
            out.put("memory_mb", app.context.getResource() == null ? 1024 : app.context.getResource().getMemorySize());
            out.put("vcores", app.context.getResource() == null ? 1 : app.context.getResource().getVirtualCores());
            out.put("launch_context", Base64.getEncoder().encodeToString(
                    ((ContainerLaunchContextPBImpl) clc).getProto().toByteArray()));
            out.put("credentials", Base64.getEncoder().encodeToString(
                    SchedulerService.amCredentials(app, this.amrm, this.schedulerService)));
            LOG.info("Application " + app.id + ": ApplicationMaster " + cid + " handed to the am pod (" + n.host + ")");
            YarnAppStore.touch(app);
        } else if (n.exitRequested || app.finished && (n.container == null || n.containerDone || "am".equals(slot))) {
            out.put("action", "exit");
            out.put("final_status", String.valueOf(app.finalStatus));
            out.put("diagnostics", app.diagnostics);
        } else {
            out.put("action", "wait");
            out.put("finished", app.finished);
            out.put("final_status", String.valueOf(app.finalStatus));
        }
        reply(ex, 200, GraalApi.JSON.writeValueAsString(out));
    }

    private void exit(HttpExchange ex, YarnApp app, String slot, JsonNode body) throws IOException {
        YarnApp.Node n = app.nodes.get(slot);
        if (n == null || body == null) {
            reply(ex, 409, "{\"message\":\"pod not registered\"}");
            return;
        }
        String cidText = body.path("container_id").asText("");
        int code = body.path("exit_code").asInt(ContainerExitStatus.INVALID);
        String diag = body.path("diagnostics").asText("");
        ContainerId cid;
        try {
            cid = ContainerId.fromString(cidText);
        } catch (IllegalArgumentException e) {
            reply(ex, 400, "{\"message\":\"unreadable container identifier\"}");
            return;
        }
        if (n.container == null || !n.container.equals(cid)) {
            reply(ex, 409, "{\"message\":\"this container is not this pod's\"}");
            return;
        }
        synchronized (app) {
            n.containerDone = true;
            if ("am".equals(slot)) {
                if (!app.finished) {
                    // the ApplicationMaster died without finishApplicationMaster
                    app.finalStatus = FinalApplicationStatus.FAILED;
                    app.diagnostics = "the ApplicationMaster stopped (code " + code + ") without finishing the application"
                            + (diag.isEmpty() ? "" : ": " + diag);
                    app.finished = true;
                }
            } else {
                app.completed.add(ContainerStatus.newInstance(cid, ContainerState.COMPLETE, diag, code));
            }
        }
        LOG.info("Application " + app.id + ": container " + cid + " (pod " + slot + ") finished, code " + code);
        YarnAppStore.touch(app);
        ObjectNode out = GraalApi.JSON.createObjectNode();
        out.put("final_status", String.valueOf(app.finalStatus));
        out.put("diagnostics", app.diagnostics);
        reply(ex, 200, GraalApi.JSON.writeValueAsString(out));
    }

    private static JsonNode readJson(InputStream in) throws IOException {
        byte[] b = in.readNBytes(1 << 20);
        return b.length == 0 ? GraalApi.JSON.createObjectNode() : GraalApi.JSON.readTree(b);
    }

    private static void reply(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }
}
