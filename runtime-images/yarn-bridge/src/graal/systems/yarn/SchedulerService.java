// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.io.DataInputByteBuffer;
import org.apache.hadoop.io.DataOutputBuffer;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.ipc.Server;
import org.apache.hadoop.security.AccessControlException;
import org.apache.hadoop.security.Credentials;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.token.SecretManager;
import org.apache.hadoop.security.token.TokenIdentifier;
import org.apache.hadoop.yarn.api.ApplicationMasterProtocol;
import org.apache.hadoop.yarn.api.protocolrecords.AllocateRequest;
import org.apache.hadoop.yarn.api.protocolrecords.AllocateResponse;
import org.apache.hadoop.yarn.api.protocolrecords.FinishApplicationMasterRequest;
import org.apache.hadoop.yarn.api.protocolrecords.FinishApplicationMasterResponse;
import org.apache.hadoop.yarn.api.protocolrecords.RegisterApplicationMasterRequest;
import org.apache.hadoop.yarn.api.protocolrecords.RegisterApplicationMasterResponse;
import org.apache.hadoop.yarn.api.records.ApplicationAccessType;
import org.apache.hadoop.yarn.api.records.ApplicationAttemptId;
import org.apache.hadoop.yarn.api.records.Container;
import org.apache.hadoop.yarn.api.records.ContainerExitStatus;
import org.apache.hadoop.yarn.api.records.ContainerId;
import org.apache.hadoop.yarn.api.records.ContainerState;
import org.apache.hadoop.yarn.api.records.ContainerStatus;
import org.apache.hadoop.yarn.api.records.NMToken;
import org.apache.hadoop.yarn.api.records.Priority;
import org.apache.hadoop.yarn.api.records.Resource;
import org.apache.hadoop.yarn.api.records.ResourceRequest;
import org.apache.hadoop.yarn.api.records.Token;
import org.apache.hadoop.yarn.exceptions.YarnException;
import org.apache.hadoop.yarn.security.AMRMTokenIdentifier;
import org.apache.hadoop.yarn.security.ContainerTokenIdentifier;
import org.apache.hadoop.yarn.security.NMTokenIdentifier;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * L'ordonnanceur émulé (ADR 0054, phase 2) : {@code ApplicationMasterProtocol} (port 8030), ce qu'un
 * ApplicationMaster stock (MRAppMaster, ApplicationMaster de Spark) appelle pour s'enregistrer, demander des
 * conteneurs et finir. Authentification : SASL TOKEN par AMRMToken seulement (clé du pont).
 *
 * <p><strong>Un conteneur YARN = un pod du run.</strong> Pour chaque conteneur demandé, le pont demande à
 * graal-api un pod de plus pour le run de l'application ({@code POST /yarn/v1/applications/{id}/containers},
 * sous l'identité du jeton de pont du client) ; le pod démarre un NodeManager émulé qui s'enregistre auprès du
 * pont ({@link NodeService}) ; le conteneur est alors rendu à l'ApplicationMaster sur ce nœud, avec son
 * NMToken et son jeton de conteneur (clé de l'application). La localité des demandes est ignorée.</p>
 */
public final class SchedulerService implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(SchedulerService.class.getName());
    static final Map<String, YarnApp> APPS = new ConcurrentHashMap<>();
    static final int NM_PORT = 8040;

    private final GraalApi api;
    private final byte[] bridgeKey;
    private final Resource maximum;
    private final int maxContainers;
    private final ExecutorService podRequests = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "yarn-pod-requests");
        t.setDaemon(true);
        return t;
    });

    public SchedulerService(GraalApi api, byte[] bridgeKey, int maxMemoryMb, int maxVcores, int maxContainers) {
        this.api = api;
        this.bridgeKey = bridgeKey;
        this.maximum = Resource.newInstance(maxMemoryMb, maxVcores);
        this.maxContainers = maxContainers;
    }

    public ApplicationMasterProtocol proxy() {
        return (ApplicationMasterProtocol) Proxy.newProxyInstance(ApplicationMasterProtocol.class.getClassLoader(),
                new Class<?>[]{ApplicationMasterProtocol.class}, this);
    }

    /** Le gestionnaire des AMRMTokens : mot de passe = HMAC(clé amrm du pont, identifiant). */
    public static final class AmrmSecretManager extends SecretManager<AMRMTokenIdentifier> {
        private final byte[] key;

        public AmrmSecretManager(byte[] bridgeKey) {
            this.key = bridgeKey == null ? null : YarnKeys.amrmKey(bridgeKey);
        }

        @Override
        protected byte[] createPassword(AMRMTokenIdentifier identifier) {
            return YarnKeys.hmac(this.key, identifier.getBytes());
        }

        @Override
        public byte[] retrievePassword(AMRMTokenIdentifier identifier) throws InvalidToken {
            if (this.key == null || identifier.getApplicationAttemptId() == null
                    || YarnAppStore.get(identifier.getApplicationAttemptId().getApplicationId().toString()) == null) {
                throw new InvalidToken("AMRMToken inconnu du pont YARN de graal");
            }
            return YarnKeys.hmac(this.key, identifier.getBytes());
        }

        @Override
        public AMRMTokenIdentifier createIdentifier() {
            return new AMRMTokenIdentifier();
        }

        org.apache.hadoop.security.token.Token<AMRMTokenIdentifier> token(ApplicationAttemptId attempt, String service) {
            AMRMTokenIdentifier id = new AMRMTokenIdentifier(attempt, 1);
            return new org.apache.hadoop.security.token.Token<>(id.getBytes(), createPassword(id), id.getKind(),
                    new Text(service));
        }
    }

    /** Les identifiants à remettre à l'ApplicationMaster : ceux du client, plus l'AMRMToken. */
    static byte[] amCredentials(YarnApp app, AmrmSecretManager amrm, String schedulerService) throws IOException {
        Credentials creds = new Credentials();
        ByteBuffer tokens = app.context.getAMContainerSpec() == null ? null : app.context.getAMContainerSpec().getTokens();
        if (tokens != null && tokens.remaining() > 0) {
            DataInputByteBuffer in = new DataInputByteBuffer();
            in.reset(tokens.duplicate());
            creds.readTokenStorageStream(in);
        }
        org.apache.hadoop.security.token.Token<AMRMTokenIdentifier> t = amrm.token(app.attempt, schedulerService);
        creds.addToken(t.getService(), t);
        DataOutputBuffer out = new DataOutputBuffer();
        creds.writeTokenStorageToStream(out);
        byte[] b = new byte[out.getLength()];
        System.arraycopy(out.getData(), 0, b, 0, out.getLength());
        return b;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return "SchedulerService";
            }
        }
        YarnApp app = caller();
        switch (method.getName()) {
            case "registerApplicationMaster": return register(app, (RegisterApplicationMasterRequest) args[0]);
            case "allocate": return allocate(app, (AllocateRequest) args[0]);
            case "finishApplicationMaster": return finish(app, (FinishApplicationMasterRequest) args[0]);
            default:
                throw new YarnException(method.getName() + " n'est pas pris en charge par l'ordonnanceur émulé de graal");
        }
    }

    private YarnApp caller() throws AccessControlException {
        UserGroupInformation ugi = Server.getRemoteUser();
        if (ugi != null) {
            for (TokenIdentifier id : ugi.getTokenIdentifiers()) {
                if (id instanceof AMRMTokenIdentifier && ((AMRMTokenIdentifier) id).getApplicationAttemptId() != null) {
                    YarnApp app = YarnAppStore.get(((AMRMTokenIdentifier) id).getApplicationAttemptId().getApplicationId().toString());
                    if (app != null) {
                        return app;
                    }
                }
            }
        }
        throw new AccessControlException("L'ordonnanceur émulé de graal exige l'AMRMToken de l'application.");
    }

    private RegisterApplicationMasterResponse register(YarnApp app, RegisterApplicationMasterRequest r) {
        app.amRegistered = true;
        if (r.getTrackingUrl() != null) {
            app.trackingUrl = r.getTrackingUrl();
        }
        LOG.info("Application " + app.id + " : ApplicationMaster enregistré (" + r.getHost() + ":" + r.getRpcPort() + ")");
        YarnAppStore.touch(app);
        Map<ApplicationAccessType, String> acls = Collections.emptyMap();
        return RegisterApplicationMasterResponse.newInstance(Resource.newInstance(128, 1), this.maximum, acls,
                ByteBuffer.wrap(YarnKeys.hmac(this.bridgeKey, "client-am|" + app.id)), Collections.emptyList(),
                "default", Collections.emptyList());
    }

    private AllocateResponse allocate(YarnApp app, AllocateRequest r) throws YarnException {
        if (app.resync) {
            // Pont redémarré : comme un ResourceManager qui a perdu l'ApplicationMaster, on lui demande de se
            // réenregistrer ; MRAppMaster et AMRMClient (Spark) renvoient alors TOUTES leurs demandes en cours.
            synchronized (app) {
                app.resync = false;
                app.asks.clear();
            }
            LOG.info("Application " + app.id + " : reprise après redémarrage, l'ApplicationMaster se réenregistre");
            throw new org.apache.hadoop.yarn.exceptions.ApplicationMasterNotRegisteredException(
                    "le pont YARN de graal a redémarré : réenregistrer l'ApplicationMaster");
        }
        List<Container> allocated = new ArrayList<>();
        List<NMToken> nmTokens = new ArrayList<>();
        List<ContainerStatus> done;
        List<YarnApp.Ask> toRequest = new ArrayList<>();
        synchronized (app) {
            if (r.getReleaseList() != null) {
                for (ContainerId released : r.getReleaseList()) {
                    YarnApp.Node n = app.containerNodes.get(released);
                    if (n != null && !n.exitRequested) {
                        n.exitRequested = true;
                        app.completed.add(ContainerStatus.newInstance(released, ContainerState.COMPLETE,
                                "Conteneur rendu par l'ApplicationMaster", ContainerExitStatus.ABORTED));
                    }
                }
            }
            if (r.getAskList() != null) {
                for (ResourceRequest rr : r.getAskList()) {
                    if (!ResourceRequest.ANY.equals(rr.getResourceName())) {
                        continue;
                    }
                    Resource cap = rr.getCapability();
                    long mem = Math.min(cap.getMemorySize(), this.maximum.getMemorySize());
                    int vc = Math.max(1, Math.min(cap.getVirtualCores(), this.maximum.getVirtualCores()));
                    YarnApp.Ask ask = new YarnApp.Ask(rr.getPriority().getPriority(), mem, vc);
                    app.asks.put(ask, Math.max(0, rr.getNumContainers()));
                }
            }
            // les nœuds libres enregistrés servent les demandes de leur forme
            for (YarnApp.Node n : app.nodes.values()) {
                if ("am".equals(n.slot) || n.container != null || n.exitRequested) {
                    continue;
                }
                YarnApp.Ask ask = app.slotAsk.get(n.slot);
                Integer want = ask == null ? null : app.asks.get(ask);
                if (want == null || want <= 0) {
                    continue;
                }
                ContainerId cid = app.nextContainerId();
                n.container = cid;
                app.containerNodes.put(cid, n);
                app.asks.put(ask, want - 1);
                allocated.add(container(app, n, cid, ask));
                nmTokens.add(nmToken(app, n));
                LOG.info("Application " + app.id + " : conteneur " + cid + " sur le pod " + n.slot + " (" + n.host + ")");
            }
            // ce qui manque encore : un pod par conteneur, demandé à graal-api
            int live = 0;
            for (YarnApp.Node n : app.nodes.values()) {
                if (!"am".equals(n.slot) && !n.exitRequested) {
                    live++;
                }
            }
            live += app.pendingSlots.size();
            for (Map.Entry<YarnApp.Ask, Integer> e : app.asks.entrySet()) {
                int pending = 0;
                for (YarnApp.Ask a : app.pendingSlots.values()) {
                    if (a.equals(e.getKey())) {
                        pending++;
                    }
                }
                int free = 0;
                for (YarnApp.Node n : app.nodes.values()) {
                    if (n.container == null && !n.exitRequested && e.getKey().equals(app.slotAsk.get(n.slot))) {
                        free++;
                    }
                }
                int need = e.getValue() - pending - free;
                while (need-- > 0 && live < this.maxContainers) {
                    toRequest.add(e.getKey());
                    live++;
                }
            }
            for (YarnApp.Ask ask : toRequest) {
                String slot = "c" + app.slotSequence.incrementAndGet();
                app.pendingSlots.put(slot, ask);
                app.slotAsk.put(slot, ask);
            }
            done = new ArrayList<>(app.completed);
            app.completed.clear();
        }
        if (!allocated.isEmpty() || !done.isEmpty() || !toRequest.isEmpty() || (r.getReleaseList() != null && !r.getReleaseList().isEmpty())
                || (r.getAskList() != null && !r.getAskList().isEmpty())) {
            YarnAppStore.touch(app);
        }
        if (!toRequest.isEmpty()) {
            requestPods(app, toRequest);
        }
        int nodes = 1 + app.nodes.size();
        return AllocateResponse.newInstance(app.responseId.incrementAndGet(), done, allocated, Collections.emptyList(),
                this.maximum, null, nodes, null, nmTokens);
    }

    private void requestPods(YarnApp app, List<YarnApp.Ask> asks) {
        List<String> slots = new ArrayList<>();
        synchronized (app) {
            Set<String> seen = new HashSet<>();
            for (Map.Entry<String, YarnApp.Ask> e : app.pendingSlots.entrySet()) {
                if (!app.nodes.containsKey(e.getKey()) && seen.add(e.getKey())) {
                    slots.add(e.getKey());
                }
            }
        }
        this.podRequests.submit(() -> {
            com.fasterxml.jackson.databind.node.ObjectNode body = GraalApi.JSON.createObjectNode();
            com.fasterxml.jackson.databind.node.ArrayNode list = body.putArray("containers");
            for (String slot : slots) {
                YarnApp.Ask ask = app.slotAsk.get(slot);
                if (ask == null) {
                    continue;
                }
                list.addObject().put("slot", slot).put("memory_mb", ask.memoryMb).put("vcores", ask.vcores);
            }
            if (list.size() == 0) {
                return;
            }
            try {
                GraalApi.Reply reply = this.api.containers(YarnKeys.nmRegistrationToken(this.bridgeKey, app.id.toString()),
                        app.id.toString(), body);
                if (reply.status / 100 != 2) {
                    LOG.warning("Application " + app.id + " : graal-api refuse les pods " + slots + " : " + reply.message());
                    app.diagnostics = "graal a refusé des conteneurs : " + reply.message();
                } else {
                    LOG.info("Application " + app.id + " : pods demandés " + slots);
                }
            } catch (IOException e) {
                LOG.warning("Application " + app.id + " : demande de pods en échec : " + e.getMessage());
            }
        });
    }

    static Container container(YarnApp app, YarnApp.Node n, ContainerId cid, YarnApp.Ask ask) {
        Resource res = ask.resource();
        Priority prio = Priority.newInstance(ask.priority);
        String nmAddr = n.host + ":" + n.port;
        ContainerTokenIdentifier ctid = new ContainerTokenIdentifier(cid, nmAddr, app.user, res,
                System.currentTimeMillis() + 7L * 24 * 3600 * 1000, 1, app.submitTime, prio, System.currentTimeMillis());
        byte[] key = NodeService.nmKeyBytes(app);
        Token ct = Token.newInstance(ctid.getBytes(), ContainerTokenIdentifier.KIND.toString(),
                YarnKeys.hmac(key, ctid.getBytes()), nmAddr);
        return Container.newInstance(cid, n.nodeId(), n.host + ":" + n.port, res, prio, ct);
    }

    static NMToken nmToken(YarnApp app, YarnApp.Node n) {
        NMTokenIdentifier id = new NMTokenIdentifier(app.attempt, n.nodeId(), app.user, 1);
        byte[] key = NodeService.nmKeyBytes(app);
        Token t = Token.newInstance(id.getBytes(), NMTokenIdentifier.KIND.toString(), YarnKeys.hmac(key, id.getBytes()),
                n.host + ":" + n.port);
        return NMToken.newInstance(n.nodeId(), t);
    }

    private FinishApplicationMasterResponse finish(YarnApp app, FinishApplicationMasterRequest r) {
        app.finalStatus = r.getFinalApplicationStatus();
        app.diagnostics = r.getDiagnostics() == null ? "" : r.getDiagnostics();
        app.finished = true;
        YarnAppStore.touch(app);
        LOG.info("Application " + app.id + " : l'ApplicationMaster finit en " + app.finalStatus
                + (app.diagnostics.isEmpty() ? "" : " (" + app.diagnostics + ")"));
        return FinishApplicationMasterResponse.newInstance(true);
    }

    static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
