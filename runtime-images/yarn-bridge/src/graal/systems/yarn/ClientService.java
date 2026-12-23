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
 * The emulated ResourceManager: {@code ApplicationClientProtocol}, what a stock Hadoop 3.x client calls
 * for {@code hadoop jar} (YARNRunner) — {@code getNewApplication}, {@code submitApplication},
 * {@code getApplicationReport}, {@code forceKillApplication} — plus enough to answer {@code yarn
 * application -list} and {@code yarn top}. Any other method answers an explicit YarnException: never an
 * empty response that would make the client believe it succeeded.
 *
 * <p><strong>One YARN application = one graal run</strong> (ADR 0018 and 0053): the submission becomes a run
 * of the bridge job, created by graal-api under the identity of the token. The state returned to the client follows the run; it
 * never goes through {@code RUNNING} (the client would then look for the ApplicationMaster on the network): a run
 * in progress is {@code ACCEPTED}, a finished run {@code FINISHED}/{@code SUCCEEDED}, a failure {@code FAILED}
 * (not {@code FINISHED}+{@code FAILED}: without a JobHistoryServer, the MapReduce client would take any
 * {@code FINISHED} for a success).</p>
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
                // ADR 0105, lot H11: `yarn logs` (attempts then containers) has no log aggregation here;
                // the refusal says where to read: the log of the application’s graal run, through the API or the console.
                case "getApplicationAttempts":
                case "getApplicationAttemptReport":
                case "getContainers":
                case "getContainerReport":
                    throw new YarnException(method.getName() + ": the graal YARN bridge does not aggregate container "
                            + "logs (ADR 0054); read the log of the application's run: "
                            + "GET /api/v1/jobs/{job_id}/runs/{run_id}/logs, or the run page in the console");
                default:
                    throw new YarnException(method.getName() + " is not supported by the graal YARN bridge "
                            + "(ADR 0054)");
            }
        }
    }

    /** The token of the connection: SASL TOKEN only. A SIMPLE connection (without a token) is refused. */
    private BridgeTokens.Claims caller() throws AccessControlException {
        if (Bridge.tokens() == null) {
            throw new AccessControlException("The graal YARN bridge is not configured (token key missing, "
                    + "YARN_BRIDGE_TOKEN_KEY): every call is refused.");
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
        throw new AccessControlException("The graal YARN bridge requires a bridge token (token file returned by "
                + "GET /api/v1/bridges/{id}, variable HADOOP_TOKEN_FILE_LOCATION); a connection without a token is "
                + "refused.");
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
            LOG.warning("Submission " + ctx.getApplicationId() + " refused by graal-api: " + reply.message());
            throw new YarnException("graal refused application " + ctx.getApplicationId() + ": " + reply.message());
        }
        String mode = reply.body == null ? "local" : reply.body.path("mode").asText("local");
        if ("distributed".equals(mode)) {
            // distributed mode: the emulated scheduler keeps the context (ApplicationMaster launch, containers)
            YarnApp created = new YarnApp(ctx.getApplicationId(), ctx, null, submitter(ctx, caller.identity));
            SchedulerService.APPS.put(ctx.getApplicationId().toString(), created);
            YarnAppStore.touch(created);
        }
        LOG.info("Application " + ctx.getApplicationId() + " (" + ctx.getApplicationType() + ", mode " + mode
                + ") submitted: run " + (reply.body == null ? "?" : reply.body.path("run_id").asText("?")));
        return SubmitApplicationResponse.newInstance();
    }

    private static final java.util.regex.Pattern MR_STAGING = java.util.regex.Pattern.compile("/staging/([A-Za-z0-9._-]{1,64})/\\.staging/");
    private static final java.util.regex.Pattern SPARK_STAGING = java.util.regex.Pattern.compile("/([A-Za-z0-9._-]{1,64})/\\.sparkStaging/");

    /**
     * The client’s Hadoop user, the one the ApplicationMaster and the containers must carry ({@code USER}):
     * with a token, the RPC does not transmit it. It is read from the staging path of the resources (MapReduce:
     * {@code …/staging/<user>/.staging/…}; Spark: {@code …/<user>/.sparkStaging/…}); failing that, the graal identity.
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
            throw new ApplicationNotFoundException("Application " + id + " does not exist in graal (or is not "
                    + "visible to this identity).");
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
            app.diagnostics = "application killed by the client";
            app.finished = true;
            YarnAppStore.touch(app);
        }
        if (reply.status == 404) {
            throw new ApplicationNotFoundException("Application " + request.getApplicationId() + " does not exist.");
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
                LOG.warning("unreadable application identifier: " + n.path("application_id").asText());
            }
        }
        return GetApplicationsResponse.newInstance(out);
    }

    private QueueInfo queue(BridgeTokens.Claims caller) {
        return QueueInfo.newInstance("default", "root.default", 1.0f, 1.0f, 0.0f, Collections.emptyList(),
                Collections.emptyList(), QueueState.RUNNING, Collections.emptySet(), "", null, false, 1.0f, 0);
    }
}
