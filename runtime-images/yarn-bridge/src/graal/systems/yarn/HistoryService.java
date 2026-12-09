// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hadoop.ipc.Server;
import org.apache.hadoop.mapreduce.v2.api.HSClientProtocol;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetCountersRequest;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetCountersResponse;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetDiagnosticsResponse;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetJobReportRequest;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetJobReportResponse;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetTaskAttemptCompletionEventsResponse;
import org.apache.hadoop.mapreduce.v2.api.protocolrecords.GetTaskReportsResponse;
import org.apache.hadoop.mapreduce.v2.api.records.CounterGroup;
import org.apache.hadoop.mapreduce.v2.api.records.Counters;
import org.apache.hadoop.mapreduce.v2.api.records.JobId;
import org.apache.hadoop.mapreduce.v2.api.records.JobState;
import org.apache.hadoop.mapreduce.v2.util.MRBuilderUtils;
import org.apache.hadoop.security.AccessControlException;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.security.token.TokenIdentifier;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.exceptions.YarnException;
import org.apache.hadoop.yarn.factories.RecordFactory;
import org.apache.hadoop.yarn.factory.providers.RecordFactoryProvider;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;

/**
 * Le JobHistoryServer émulé ({@code HSClientProtocol}, port 10020 par défaut) : sans lui, un client
 * MapReduce dont l'application est {@code FINISHED} se rabat sur {@code 0.0.0.0:10020} et échoue. Il rend
 * l'état du job (celui du run graal) et ses compteurs quand le run les a publiés
 * ({@code GRAAL_RUN_RESULTS} de {@link LocalReplay}). Même règle que le RM : un jeton de pont (sorte
 * {@code MR_DELEGATION_TOKEN}, même identifiant) est exigé.
 */
public final class HistoryService implements InvocationHandler {

    private static final RecordFactory RECORDS = RecordFactoryProvider.getRecordFactory(null);

    private final GraalApi api;

    public HistoryService(GraalApi api) {
        this.api = api;
    }

    public HSClientProtocol proxy() {
        return (HSClientProtocol) Proxy.newProxyInstance(HSClientProtocol.class.getClassLoader(),
                new Class<?>[]{HSClientProtocol.class}, this);
    }

    private BridgeTokens.Claims caller() throws AccessControlException {
        if (Bridge.tokens() == null) {
            throw new AccessControlException("Le pont YARN de graal n'est pas configuré (clé des jetons absente, "
                    + "YARN_BRIDGE_TOKEN_KEY) : tout appel est refusé.");
        }
        UserGroupInformation ugi = Server.getRemoteUser();
        if (ugi != null) {
            for (TokenIdentifier id : ugi.getTokenIdentifiers()) {
                if (id instanceof GraalYarnTokenIdentifier) {
                    BridgeTokens.Claims c = Bridge.tokens().verify(((GraalYarnTokenIdentifier) id).getToken(),
                            System.currentTimeMillis() / 1000).orElse(null);
                    if (c != null) {
                        return c;
                    }
                }
            }
        }
        throw new AccessControlException("L'historique MapReduce de graal exige un jeton de pont.");
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return "HistoryService";
            }
        }
        if (method.getName().equals("getConnectAddress")) {
            return null;
        }
        BridgeTokens.Claims caller = caller();
        switch (method.getName()) {
            case "getJobReport": {
                JobId jobId = ((GetJobReportRequest) args[0]).getJobId();
                JsonNode app = application(caller, jobId);
                GetJobReportResponse r = RECORDS.newRecordInstance(GetJobReportResponse.class);
                JobState st = state(app.path("state").asText(""));
                long start = app.path("start").asLong(0);
                long finish = app.path("finish").asLong(0);
                float p = st == JobState.RUNNING ? 0.5f : 1.0f;
                r.setJobReport(MRBuilderUtils.newJobReport(jobId, app.path("name").asText(""),
                        app.path("user").asText(caller.identity), st, start, start, finish, p, p, p, p, "",
                        Collections.emptyList(), false, app.path("diagnostics").asText("")));
                return r;
            }
            case "getCounters": {
                JsonNode app = application(caller, ((GetCountersRequest) args[0]).getJobId());
                GetCountersResponse r = RECORDS.newRecordInstance(GetCountersResponse.class);
                r.setCounters(counters(app.path("counters")));
                return r;
            }
            case "getTaskReports": {
                GetTaskReportsResponse r = RECORDS.newRecordInstance(GetTaskReportsResponse.class);
                r.addAllTaskReports(Collections.emptyList());
                return r;
            }
            case "getTaskAttemptCompletionEvents": {
                GetTaskAttemptCompletionEventsResponse r =
                        RECORDS.newRecordInstance(GetTaskAttemptCompletionEventsResponse.class);
                r.addAllCompletionEvents(Collections.emptyList());
                return r;
            }
            case "getDiagnostics": {
                GetDiagnosticsResponse r = RECORDS.newRecordInstance(GetDiagnosticsResponse.class);
                r.addAllDiagnostics(Collections.emptyList());
                return r;
            }
            default:
                throw new YarnException(method.getName() + " n'est pas pris en charge par l'historique MapReduce de graal "
                        + "(ADR 0054)");
        }
    }

    private JsonNode application(BridgeTokens.Claims caller, JobId jobId) throws IOException, YarnException {
        ApplicationId appId = jobId.getAppId();
        GraalApi.Reply reply = this.api.report(caller.token, appId.toString());
        if (reply.status / 100 != 2 || reply.body == null) {
            throw new YarnException("graal-api : " + reply.message());
        }
        return reply.body;
    }

    static JobState state(String graalStatus) {
        switch (ClientService.state(graalStatus)) {
            case FINISHED: return JobState.SUCCEEDED;
            case FAILED: return JobState.FAILED;
            case KILLED: return JobState.KILLED;
            default: return JobState.RUNNING;
        }
    }

    /** {"groupe": {"compteur": valeur}} → compteurs MapReduce. */
    static Counters counters(JsonNode groups) {
        Counters out = RECORDS.newRecordInstance(Counters.class);
        if (groups == null || !groups.isObject()) {
            return out;
        }
        Iterator<Map.Entry<String, JsonNode>> it = groups.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> g = it.next();
            CounterGroup group = RECORDS.newRecordInstance(CounterGroup.class);
            group.setName(g.getKey());
            group.setDisplayName(g.getKey());
            Iterator<Map.Entry<String, JsonNode>> cs = g.getValue().fields();
            while (cs.hasNext()) {
                Map.Entry<String, JsonNode> c = cs.next();
                org.apache.hadoop.mapreduce.v2.api.records.Counter counter =
                        RECORDS.newRecordInstance(org.apache.hadoop.mapreduce.v2.api.records.Counter.class);
                counter.setName(c.getKey());
                counter.setDisplayName(c.getKey());
                counter.setValue(c.getValue().asLong());
                group.setCounter(c.getKey(), counter);
            }
            out.setCounterGroup(g.getKey(), group);
        }
        return out;
    }
}
