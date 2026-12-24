/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.security.Credentials;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.hadoop.yarn.api.ApplicationClientProtocol;
import org.apache.hadoop.yarn.api.protocolrecords.KillApplicationRequest;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ApplicationReport;
import org.apache.hadoop.yarn.api.records.ApplicationSubmissionContext;
import org.apache.hadoop.yarn.api.records.ContainerLaunchContext;
import org.apache.hadoop.yarn.api.records.Resource;
import org.apache.hadoop.yarn.client.ClientRMProxy;
import org.apache.hadoop.yarn.client.api.YarnClient;
import org.apache.hadoop.yarn.client.api.YarnClientApplication;
import org.apache.hadoop.yarn.exceptions.ApplicationNotFoundException;
import org.apache.hadoop.util.VersionInfo;

import java.security.PrivilegedExceptionAction;
import java.util.Collections;
import java.util.List;

/**
 * The compatibility probe of the YARN bridge (ADR 0105, lot H12), compiled and launched with the jars of ONE Hadoop
 * client (3.1.1, 3.3.6, 3.4.3…). It plays the protocol of a `yarn jar` against the emulated RM: RPC and SASL TOKEN
 * negotiation, getNewApplication, submitApplication, getApplicationReport, getApplications, an unknown application, kill, and
 * the refusal of a connection without a token. One `OK`/`KO` line per check; code 1 at the first KO.
 *
 *     java -cp <client>:. CompatProbe <bridge host:port> <token file>
 */
public class CompatProbe {

    private static int failures;

    private static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "OK " : "KO ") + name + (detail == null ? "" : " — " + detail));
        if (!ok) {
            failures++;
        }
    }

    public static void main(String[] args) throws Exception {
        String rm = args[0];
        Configuration conf = new Configuration(false);
        conf.set("yarn.resourcemanager.address", rm);
        conf.set("hadoop.security.authentication", "simple");
        conf.set("yarn.client.application-client-protocol.poll-timeout-ms", "20000");
        conf.set("ipc.client.connect.max.retries", "2");
        conf.set("yarn.resourcemanager.connect.max-wait.ms", "15000");
        conf.set("yarn.resourcemanager.connect.retry-interval.ms", "1000");
        UserGroupInformation.setConfiguration(conf);
        System.out.println("client Hadoop " + VersionInfo.getVersion());

        UserGroupInformation withToken = UserGroupInformation.createRemoteUser("graal-compat");
        withToken.addCredentials(Credentials.readTokenStorageFile(new Path("file://" + args[1]), conf));
        withToken.doAs((PrivilegedExceptionAction<Void>) () -> {
            YarnClient yarn = YarnClient.createYarnClient();
            yarn.init(conf);
            yarn.start();
            try {
                YarnClientApplication app = yarn.createApplication();
                ApplicationId id = app.getNewApplicationResponse().getApplicationId();
                check("getNewApplication", id != null, String.valueOf(id));
                ApplicationSubmissionContext ctx = app.getApplicationSubmissionContext();
                ctx.setApplicationName("graal-compat");
                ctx.setApplicationType("MAPREDUCE");
                ctx.setResource(Resource.newInstance(1024, 1));
                ctx.setAMContainerSpec(ContainerLaunchContext.newInstance(Collections.emptyMap(), Collections.emptyMap(),
                        java.util.Collections.singletonList("echo graal-compat"), null, null, null));
                ApplicationId submitted = yarn.submitApplication(ctx);
                check("submitApplication", id.equals(submitted), String.valueOf(submitted));
                ApplicationReport report = yarn.getApplicationReport(id);
                check("getApplicationReport", "graal-compat".equals(report.getName()), report.getYarnApplicationState() + ", "
                        + report.getDiagnostics());
                boolean listed = yarn.getApplications().stream().anyMatch(r -> id.equals(r.getApplicationId()));
                check("getApplications", listed, null);
                try {
                    yarn.getApplicationReport(ApplicationId.newInstance(1L, 999999));
                    check("unknown application", false, "no error");
                } catch (ApplicationNotFoundException e) {
                    check("unknown application", true, "ApplicationNotFoundException");
                }
                ApplicationClientProtocol rmProxy = ClientRMProxy.createRMProxy(conf, ApplicationClientProtocol.class);
                rmProxy.forceKillApplication(KillApplicationRequest.newInstance(id));
                check("forceKillApplication", true, null);
            } finally {
                yarn.stop();
            }
            return null;
        });

        UserGroupInformation without = UserGroupInformation.createRemoteUser("no-token");
        without.doAs((PrivilegedExceptionAction<Void>) () -> {
            YarnClient yarn = YarnClient.createYarnClient();
            yarn.init(conf);
            yarn.start();
            try {
                yarn.getApplications();
                check("refusal without a token", false, "served without a token");
            } catch (Exception e) {
                String message = String.valueOf(e.getMessage());
                check("refusal without a token", message.contains("requires a bridge token") || message.contains("AccessControlException"),
                        e.getClass().getSimpleName());
            } finally {
                yarn.stop();
            }
            return null;
        });
        System.out.println(failures == 0 ? "COMPAT OK" : "COMPAT KO (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }
}
