// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hadoop.ipc.Server;
import org.apache.hadoop.security.AccessControlException;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.token.TokenIdentifier;
import org.apache.hadoop.yarn.api.ApplicationClientProtocol;
import org.apache.hadoop.yarn.api.protocolrecords.GetApplicationReportRequest;
import org.apache.hadoop.yarn.api.protocolrecords.GetApplicationReportResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetApplicationsResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetClusterMetricsResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetClusterNodesResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetNewApplicationResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetQueueInfoResponse;
import org.apache.hadoop.yarn.api.protocolrecords.GetQueueUserAclsInfoResponse;
import org.apache.hadoop.yarn.api.protocolrecords.KillApplicationRequest;
import org.apache.hadoop.yarn.api.protocolrecords.KillApplicationResponse;
import org.apache.hadoop.yarn.api.protocolrecords.SubmitApplicationRequest;
import org.apache.hadoop.yarn.api.protocolrecords.SubmitApplicationResponse;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.ApplicationSubmissionContext;
import org.apache.hadoop.yarn.api.records.ContainerLaunchContext;
import org.apache.hadoop.yarn.api.records.FinalApplicationStatus;
import org.apache.hadoop.yarn.api.records.LocalResource;
import org.apache.hadoop.yarn.api.records.QueueInfo;
import org.apache.hadoop.yarn.api.records.QueueState;
import org.apache.hadoop.yarn.api.records.Resource;
import org.apache.hadoop.yarn.api.records.URL;
import org.apache.hadoop.yarn.api.records.YarnApplicationState;
import org.apache.hadoop.yarn.api.records.YarnClusterMetrics;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.apache.hadoop.yarn.exceptions.YarnException;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Le ResourceManager émulé : {@code ApplicationClientProtocol}, ce qu'un client Hadoop 3.x stock appelle
 * pour {@code hadoop jar} (YARNRunner) — {@code getNewApplication}, {@code submitApplication},
 * {@code getApplicationReport}, {@code forceKillApplication} — plus de quoi répondre à {@code yarn
 * application -list} et {@code yarn top}. Toute autre méthode répond une YarnException nommée : jamais une
 * réponse vide qui ferait croire au client qu'elle a réussi.
 *
 * <p><strong>Une application YARN = un run graal</strong> (ADR 0018 et 0053) : la soumission devient un run
 * du job du pont, créé par graal-api sous l'identité du jeton. L'état rendu au client suit le run ; il ne
 * passe jamais par {@code RUNNING} (le client chercherait alors l'ApplicationMaster sur le réseau) : un run
 * en cours est {@code ACCEPTED}, un run terminé {@code FINISHED}/{@code SUCCEEDED}, un échec {@code FAILED}
 * (pas {@code FINISHED}+{@code FAILED} : sans JobHistoryServer, le client MapReduce prendrait tout
 * {@code FINISHED} pour un succès).</p>
 */
public final class ClientService implements InvocationHandler {

    private static final Logger LOG = Logger.getLogger(ClientService.class.getName());

    private final GraalApi api;
    private final long clusterTimestamp = System.currentTimeMillis();
    private final AtomicInteger sequence = new AtomicInteger(ThreadLocalRandom.current().nextInt(1, 100_000));
    private final Resource maximum;

    public ClientService(GraalApi api, int maxMemoryMb, int maxVcores) {
        this.api = api;
        this.maximum = Resource.newInstance(maxMemoryMb, maxVcores);
    }

    public ApplicationClientProtocol proxy() {
        return (ApplicationClientProtocol) Proxy.newProxyInstance(ApplicationClientProtocol.class.getClassLoader(),
                new Class<?>[]{ApplicationClientProtocol.class}, this);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return "ClientService";
            }
        }
        BridgeTokens.Claims caller = caller();
        {
            switch (method.getName()) {
                case "getNewApplication": return newApplication();
                case "submitApplication": return submit(caller, (SubmitApplicationRequest) args[0]);
                case "getApplicationReport": return report(caller, (GetApplicationReportRequest) args[0]);
                case "forceKillApplication": return kill(caller, (KillApplicationRequest) args[0]);
                case "getApplications": return applications(caller);
                case "getClusterMetrics":
                    return GetClusterMetricsResponse.newInstance(YarnClusterMetrics.newInstance(1));
                case "getClusterNodes": return GetClusterNodesResponse.newInstance(Collections.emptyList());
                case "getQueueInfo": return GetQueueInfoResponse.newInstance(queue(caller));
                case "getQueueUserAcls": return GetQueueUserAclsInfoResponse.newInstance(Collections.emptyList());
                // ADR 0105, lot H11 : `yarn logs` (tentatives puis conteneurs) n'a pas d'agrégation de journaux ici ;
                // le refus dit où lire : le journal du run graal de l'application, par l'API ou la console.
                case "getApplicationAttempts":
                case "getApplicationAttemptReport":
                case "getContainers":
                case "getContainerReport":
                    throw new YarnException(method.getName() + " : le pont YARN de graal n'agrège pas les journaux des "
                            + "conteneurs (ADR 0054) ; lire le journal du run de l'application : "
                            + "GET /api/v1/jobs/{job_id}/runs/{run_id}/logs, ou la page du run dans la console");
                default:
                    throw new YarnException(method.getName() + " n'est pas pris en charge par le pont YARN de graal "
                            + "(ADR 0054)");
            }
        }
    }

    /** Le jeton de la connexion : SASL TOKEN seulement. Une connexion SIMPLE (sans jeton) est refusée. */
    private BridgeTokens.Claims caller() throws AccessControlException {
        if (Bridge.tokens() == null) {
            throw new AccessControlException("Le pont YARN de graal n'est pas configuré (clé des jetons absente, "
                    + "YARN_BRIDGE_TOKEN_KEY) : tout appel est refusé.");
        }
        UserGroupInformation ugi = Server.getRemoteUser();
        if (ugi != null) {
            for (TokenIdentifier id : ugi.getTokenIdentifiers()) {
                if (id instanceof GraalYarnTokenIdentifier) {
                    String token = ((GraalYarnTokenIdentifier) id).getToken();
                    BridgeTokens.Claims c = Bridge.tokens().verify(token, System.currentTimeMillis() / 1000).orElse(null);
                    if (c != null) {
                        return c;
                    }
                }
            }
        }
        throw new AccessControlException("Le pont YARN de graal exige un jeton de pont (fichier de jetons rendu par "
                + "GET /api/v1/bridges/{id}, variable HADOOP_TOKEN_FILE_LOCATION) ; une connexion sans jeton est "
                + "refusée.");
    }

    private GetNewApplicationResponse newApplication() {
        ApplicationId id = ApplicationId.newInstance(this.clusterTimestamp, this.sequence.incrementAndGet());
        return GetNewApplicationResponse.newInstance(id, this.maximum, this.maximum);
    }

    private SubmitApplicationResponse submit(BridgeTokens.Claims caller, SubmitApplicationRequest request)
            throws YarnException, IOException {
        ApplicationSubmissionContext ctx = request.getApplicationSubmissionContext();
        ObjectNode body = GraalApi.JSON.createObjectNode();
        body.put("application_id", ctx.getApplicationId().toString());
        body.put("name", ctx.getApplicationName());
        body.put("type", ctx.getApplicationType());
        body.put("queue", ctx.getQueue());
        body.put("max_attempts", ctx.getMaxAppAttempts());
        Resource r = ctx.getResource();
        if (r != null) {
            body.put("memory_mb", r.getMemorySize());
            body.put("vcores", r.getVirtualCores());
        }
        ArrayNode tags = body.putArray("tags");
        if (ctx.getApplicationTags() != null) {
            ctx.getApplicationTags().forEach(tags::add);
        }
        ObjectNode am = body.putObject("am");
        ContainerLaunchContext clc = ctx.getAMContainerSpec();
        ArrayNode commands = am.putArray("commands");
        ObjectNode env = am.putObject("environment");
        ArrayNode resources = am.putArray("resources");
        if (clc != null) {
            if (clc.getCommands() != null) {
                clc.getCommands().forEach(commands::add);
            }
            if (clc.getEnvironment() != null) {
                clc.getEnvironment().forEach(env::put);
            }
            if (clc.getLocalResources() != null) {
                for (Map.Entry<String, LocalResource> e : clc.getLocalResources().entrySet()) {
                    LocalResource lr = e.getValue();
                    ObjectNode n = resources.addObject();
                    n.put("name", e.getKey());
                    n.put("url", toUri(lr.getResource()));
                    n.put("type", String.valueOf(lr.getType()));
                    n.put("visibility", String.valueOf(lr.getVisibility()));
                    n.put("size", lr.getSize());
                }
            }
        }
        GraalApi.Reply reply = this.api.submit(caller.token, body);
        if (reply.status / 100 != 2) {
            LOG.warning("Soumission " + ctx.getApplicationId() + " refusée par graal-api : " + reply.message());
            throw new YarnException("graal a refusé l'application " + ctx.getApplicationId() + " : " + reply.message());
        }
        String mode = reply.body == null ? "local" : reply.body.path("mode").asText("local");
        if ("distributed".equals(mode)) {
            // mode réparti : l'ordonnanceur émulé garde le contexte (lancement de l'ApplicationMaster, conteneurs)
            YarnApp created = new YarnApp(ctx.getApplicationId(), ctx, null, submitter(ctx, caller.identity));
            SchedulerService.APPS.put(ctx.getApplicationId().toString(), created);
            YarnAppStore.touch(created);
        }
        LOG.info("Application " + ctx.getApplicationId() + " (" + ctx.getApplicationType() + ", mode " + mode
                + ") soumise : run " + (reply.body == null ? "?" : reply.body.path("run_id").asText("?")));
        return SubmitApplicationResponse.newInstance();
    }

    private static final java.util.regex.Pattern MR_STAGING = java.util.regex.Pattern.compile("/staging/([A-Za-z0-9._-]{1,64})/\\.staging/");
    private static final java.util.regex.Pattern SPARK_STAGING = java.util.regex.Pattern.compile("/([A-Za-z0-9._-]{1,64})/\\.sparkStaging/");

    /**
     * L'utilisateur Hadoop du client, celui que l'ApplicationMaster et les conteneurs doivent porter ({@code USER}) :
     * avec un jeton, le RPC ne le transmet pas. Il se lit dans le chemin de staging des ressources (MapReduce :
     * {@code …/staging/<user>/.staging/…} ; Spark : {@code …/<user>/.sparkStaging/…}) ; à défaut, l'identité graal.
     */
    static String submitter(ApplicationSubmissionContext ctx, String fallback) {
        ContainerLaunchContext clc = ctx.getAMContainerSpec();
        if (clc != null && clc.getLocalResources() != null) {
            for (LocalResource lr : clc.getLocalResources().values()) {
                String u = toUri(lr.getResource());
                java.util.regex.Matcher m = MR_STAGING.matcher(u);
                if (m.find()) {
                    return m.group(1);
                }
                m = SPARK_STAGING.matcher(u);
                if (m.find()) {
                    return m.group(1);
                }
            }
        }
        return fallback;
    }

    static String toUri(URL url) {
        if (url == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (url.getScheme() != null) {
            sb.append(url.getScheme()).append("://");
        }
        if (url.getHost() != null) {
            sb.append(url.getHost());
            if (url.getPort() > 0) {
                sb.append(':').append(url.getPort());
            }
        }
        sb.append(url.getFile() == null ? "" : url.getFile());
        return sb.toString();
    }

    private GetApplicationReportResponse report(BridgeTokens.Claims caller, GetApplicationReportRequest request)
            throws YarnException, IOException {
        ApplicationId id = request.getApplicationId();
        GraalApi.Reply reply = this.api.report(caller.token, id.toString());
        if (reply.status == 404) {
            throw new ApplicationNotFoundException("L'application " + id + " n'existe pas dans graal (ou n'est pas "
                    + "visible par cette identité).");
        }
        if (reply.status / 100 != 2 || reply.body == null) {
            throw new YarnException("graal-api : " + reply.message());
        }
        return GetApplicationReportResponse.newInstance(toReport(id, caller, reply.body));
    }

    static YarnApplicationState state(String graalStatus) {
        String s = graalStatus == null ? "" : graalStatus.trim().toLowerCase();
        switch (s) {
            case "complete": case "completed": case "succeeded": case "success": return YarnApplicationState.FINISHED;
            case "failed": case "error": return YarnApplicationState.FAILED;
            case "killed": case "cancelled": case "canceled": case "stopped": case "aborted": return YarnApplicationState.KILLED;
            default: return YarnApplicationState.ACCEPTED;
        }
    }

    static FinalApplicationStatus finalStatus(YarnApplicationState st) {
        switch (st) {
            case FINISHED: return FinalApplicationStatus.SUCCEEDED;
            case FAILED: return FinalApplicationStatus.FAILED;
            case KILLED: return FinalApplicationStatus.KILLED;
            default: return FinalApplicationStatus.UNDEFINED;
        }
    }

    private ApplicationReport toReport(ApplicationId id, BridgeTokens.Claims caller, JsonNode n) {
        YarnApplicationState st = state(n.path("state").asText(""));
        String user = n.path("user").asText(caller.identity);
        if (user.isEmpty()) {
            user = caller.identity;
        }
        String diag = n.path("diagnostics").asText("");
        if (diag.isEmpty()) {
            diag = "run graal " + n.path("run_id").asText("?") + " : " + n.path("state").asText("?");
        }
        long start = n.path("start").asLong(0);
        long finish = st == YarnApplicationState.ACCEPTED ? 0 : n.path("finish").asLong(0);
        return ApplicationReport.newInstance(id, null, user, n.path("queue").asText("default"),
                n.path("name").asText(""), "N/A", -1, null, st, diag, "", start, start, finish, finalStatus(st), null, "",
                st == YarnApplicationState.ACCEPTED ? 0.5f : 1.0f, n.path("type").asText("MAPREDUCE"), null);
    }

    private KillApplicationResponse kill(BridgeTokens.Claims caller, KillApplicationRequest request)
            throws YarnException, IOException {
        GraalApi.Reply reply = this.api.kill(caller.token, request.getApplicationId().toString());
        YarnApp app = YarnAppStore.get(request.getApplicationId().toString());
        if (app != null && reply.status / 100 == 2) {
            app.finalStatus = FinalApplicationStatus.KILLED;
            app.diagnostics = "application tuée par le client";
            app.finished = true;
            YarnAppStore.touch(app);
        }
        if (reply.status == 404) {
            throw new ApplicationNotFoundException("L'application " + request.getApplicationId() + " n'existe pas.");
        }
        if (reply.status / 100 != 2) {
            throw new YarnException("graal-api : " + reply.message());
        }
        return KillApplicationResponse.newInstance(true);
    }

    private GetApplicationsResponse applications(BridgeTokens.Claims caller) throws YarnException, IOException {
        GraalApi.Reply reply = this.api.list(caller.token);
        if (reply.status / 100 != 2 || reply.body == null) {
            throw new YarnException("graal-api : " + reply.message());
        }
        List<ApplicationReport> out = new ArrayList<>();
        for (JsonNode n : reply.body.path("applications")) {
            try {
                ApplicationId id = ApplicationId.fromString(n.path("application_id").asText());
                out.add(toReport(id, caller, n));
            } catch (IllegalArgumentException e) {
                LOG.warning("identifiant d'application illisible : " + n.path("application_id").asText());
            }
        }
        return GetApplicationsResponse.newInstance(out);
    }

    private QueueInfo queue(BridgeTokens.Claims caller) {
        return QueueInfo.newInstance("default", "root.default", 1.0f, 1.0f, 0.0f, Collections.emptyList(),
                Collections.emptyList(), QueueState.RUNNING, Collections.emptySet(), "", null, false, 1.0f, 0);
    }
}
