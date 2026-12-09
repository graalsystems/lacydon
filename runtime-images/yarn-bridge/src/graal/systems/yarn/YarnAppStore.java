// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ContainerId;
import org.apache.hadoop.yarn.api.records.ContainerState;
import org.apache.hadoop.yarn.api.records.ContainerStatus;
import org.apache.hadoop.yarn.api.records.FinalApplicationStatus;
import org.apache.hadoop.yarn.api.records.impl.pb.ApplicationSubmissionContextPBImpl;
import org.apache.hadoop.yarn.proto.YarnProtos;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * L'état des applications réparties, PERSISTÉ par graal-api ({@code /yarn/v1/applications/{id}/state}, jeton de
 * l'application, table {@code s_system.yarn_application_state}) : un redémarrage du pont reprend les applications
 * en cours au lieu de les faire échouer (ADR 0054, phase 2). Écriture différée et regroupée (au plus une par
 * application et par seconde) ; relecture paresseuse, au premier appel qui nomme une application inconnue (un
 * NodeManager, l'ApplicationMaster par son AMRMToken).
 */
final class YarnAppStore {

    private static final Logger LOG = Logger.getLogger(YarnAppStore.class.getName());
    private static volatile YarnAppStore instance;

    private final GraalApi api;
    private final byte[] bridgeKey;
    private final Set<String> dirty = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "yarn-state-writer");
        t.setDaemon(true);
        return t;
    });

    private YarnAppStore(GraalApi api, byte[] bridgeKey) {
        this.api = api;
        this.bridgeKey = bridgeKey;
        this.writer.scheduleWithFixedDelay(this::flush, 1, 1, TimeUnit.SECONDS);
    }

    static void init(GraalApi api, byte[] bridgeKey) {
        if (bridgeKey != null) {
            instance = new YarnAppStore(api, bridgeKey);
        }
    }

    /** Note qu'une application a changé : elle sera écrite à la prochaine seconde. */
    static void touch(YarnApp app) {
        YarnAppStore s = instance;
        if (s != null && app != null) {
            s.dirty.add(app.id.toString());
        }
    }

    /** L'application, en mémoire ou relue chez graal-api ; {@code null} si graal-api ne la connaît pas. */
    static YarnApp get(String applicationId) {
        YarnApp app = SchedulerService.APPS.get(applicationId);
        if (app != null || instance == null) {
            return app;
        }
        synchronized (YarnAppStore.class) {
            app = SchedulerService.APPS.get(applicationId);
            if (app == null) {
                app = instance.restore(applicationId);
                if (app != null) {
                    SchedulerService.APPS.put(applicationId, app);
                }
            }
            return app;
        }
    }

    private String token(String applicationId) {
        return YarnKeys.nmRegistrationToken(this.bridgeKey, applicationId);
    }

    private void flush() {
        for (String id : Set.copyOf(this.dirty)) {
            this.dirty.remove(id);
            YarnApp app = SchedulerService.APPS.get(id);
            if (app == null) {
                continue;
            }
            try {
                String json;
                synchronized (app) {
                    json = GraalApi.JSON.writeValueAsString(toJson(app));
                }
                GraalApi.Reply r = this.api.saveState(token(id), id, json);
                if (r.status / 100 != 2) {
                    LOG.warning("Application " + id + " : état non écrit (" + r.message() + ")");
                }
            } catch (IOException | RuntimeException e) {
                this.dirty.add(id);
                LOG.warning("Application " + id + " : état non écrit (" + e.getMessage() + "), nouvel essai");
            }
        }
    }

    private YarnApp restore(String applicationId) {
        try {
            GraalApi.Reply r = this.api.loadState(token(applicationId), applicationId);
            if (r.status / 100 != 2 || r.body == null || !r.body.hasNonNull("state")) {
                return null;
            }
            YarnApp app = fromJson(GraalApi.JSON.readTree(r.body.get("state").asText()));
            // les demandes non encore écrites sont perdues : l'ApplicationMaster les renverra toutes (resync)
            app.resync = app.amRegistered && !app.finished;
            LOG.info("Application " + applicationId + " : état relu chez graal-api (reprise après redémarrage du pont)");
            return app;
        } catch (IOException | RuntimeException e) {
            LOG.warning("Application " + applicationId + " : état illisible (" + e + ")");
            return null;
        }
    }

    static ObjectNode toJson(YarnApp app) {
        ObjectNode n = GraalApi.JSON.createObjectNode();
        n.put("v", 1);
        n.put("application_id", app.id.toString());
        n.put("context", Base64.getEncoder().encodeToString(
                ((ApplicationSubmissionContextPBImpl) app.context).getProto().toByteArray()));
        n.put("user", app.user);
        n.put("submit_time", app.submitTime);
        n.put("container_sequence", app.containerSequence.get());
        n.put("slot_sequence", app.slotSequence.get());
        n.put("response_id", app.responseId.get());
        n.put("am_launched", app.amLaunched);
        n.put("am_registered", app.amRegistered);
        n.put("finished", app.finished);
        n.put("final_status", String.valueOf(app.finalStatus));
        n.put("diagnostics", app.diagnostics);
        ArrayNode nodes = n.putArray("nodes");
        for (YarnApp.Node node : app.nodes.values()) {
            ObjectNode o = nodes.addObject();
            o.put("slot", node.slot).put("host", node.host).put("port", node.port).put("memory_mb", node.memoryMb)
                    .put("vcores", node.vcores).put("exit_requested", node.exitRequested).put("container_done", node.containerDone);
            if (node.container != null) {
                o.put("container", node.container.toString());
            }
        }
        ObjectNode slots = n.putObject("slots");
        for (Map.Entry<String, YarnApp.Ask> e : app.slotAsk.entrySet()) {
            slots.set(e.getKey(), ask(e.getValue()).put("pending", app.pendingSlots.containsKey(e.getKey())));
        }
        ArrayNode asks = n.putArray("asks");
        for (Map.Entry<YarnApp.Ask, Integer> e : app.asks.entrySet()) {
            asks.add(ask(e.getKey()).put("count", e.getValue()));
        }
        ArrayNode completed = n.putArray("completed");
        for (ContainerStatus cs : app.completed) {
            completed.addObject().put("container", cs.getContainerId().toString()).put("exit", cs.getExitStatus())
                    .put("diagnostics", cs.getDiagnostics());
        }
        return n;
    }

    private static ObjectNode ask(YarnApp.Ask a) {
        return GraalApi.JSON.createObjectNode().put("priority", a.priority).put("memory_mb", a.memoryMb).put("vcores", a.vcores);
    }

    private static YarnApp.Ask ask(JsonNode n) {
        return new YarnApp.Ask(n.path("priority").asInt(), n.path("memory_mb").asLong(), n.path("vcores").asInt(1));
    }

    static YarnApp fromJson(JsonNode n) throws IOException {
        ApplicationSubmissionContextPBImpl ctx = new ApplicationSubmissionContextPBImpl(
                YarnProtos.ApplicationSubmissionContextProto.parseFrom(Base64.getDecoder().decode(n.path("context").asText())));
        ApplicationId id = ApplicationId.fromString(n.path("application_id").asText());
        YarnApp app = new YarnApp(id, ctx, null, n.path("user").asText(), n.path("submit_time").asLong());
        app.containerSequence.set(n.path("container_sequence").asLong(1));
        app.slotSequence.set(n.path("slot_sequence").asInt());
        app.responseId.set(n.path("response_id").asInt());
        app.amLaunched = n.path("am_launched").asBoolean();
        app.amRegistered = n.path("am_registered").asBoolean();
        app.finished = n.path("finished").asBoolean();
        app.finalStatus = FinalApplicationStatus.valueOf(n.path("final_status").asText("UNDEFINED"));
        app.diagnostics = n.path("diagnostics").asText("");
        for (JsonNode o : n.path("nodes")) {
            YarnApp.Node node = new YarnApp.Node(o.path("slot").asText(), o.path("host").asText(), o.path("port").asInt(),
                    o.path("memory_mb").asInt(), o.path("vcores").asInt(1));
            node.exitRequested = o.path("exit_requested").asBoolean();
            node.containerDone = o.path("container_done").asBoolean();
            if (o.hasNonNull("container")) {
                node.container = ContainerId.fromString(o.get("container").asText());
                app.containerNodes.put(node.container, node);
            }
            app.nodes.put(node.slot, node);
        }
        n.path("slots").fields().forEachRemaining(e -> {
            app.slotAsk.put(e.getKey(), ask(e.getValue()));
            if (e.getValue().path("pending").asBoolean()) {
                app.pendingSlots.put(e.getKey(), ask(e.getValue()));
            }
        });
        for (JsonNode a : n.path("asks")) {
            app.asks.put(ask(a), a.path("count").asInt());
        }
        for (JsonNode c : n.path("completed")) {
            app.completed.add(ContainerStatus.newInstance(ContainerId.fromString(c.path("container").asText()),
                    ContainerState.COMPLETE, c.path("diagnostics").asText(""), c.path("exit").asInt()));
        }
        return app;
    }
}
