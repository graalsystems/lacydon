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
 * La sonde de compatibilité du pont YARN (ADR 0105, lot H12), compilée et lancée avec les jars d'UN client Hadoop
 * (3.1.1, 3.3.6, 3.4.3…). Elle joue le protocole d'un `yarn jar` contre le RM émulé : négociation RPC et SASL TOKEN,
 * getNewApplication, submitApplication, getApplicationReport, getApplications, une application inconnue, l'arrêt, et
 * le refus d'une connexion sans jeton. Une ligne `OK`/`KO` par contrôle ; code 1 au premier KO.
 *
 *     java -cp <client>:. CompatProbe <hôte:port du pont> <fichier de jetons>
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
                    check("application inconnue", false, "aucune erreur");
                } catch (ApplicationNotFoundException e) {
                    check("application inconnue", true, "ApplicationNotFoundException");
                }
                ApplicationClientProtocol rmProxy = ClientRMProxy.createRMProxy(conf, ApplicationClientProtocol.class);
                rmProxy.forceKillApplication(KillApplicationRequest.newInstance(id));
                check("forceKillApplication", true, null);
            } finally {
                yarn.stop();
            }
            return null;
        });

        UserGroupInformation without = UserGroupInformation.createRemoteUser("sans-jeton");
        without.doAs((PrivilegedExceptionAction<Void>) () -> {
            YarnClient yarn = YarnClient.createYarnClient();
            yarn.init(conf);
            yarn.start();
            try {
                yarn.getApplications();
                check("refus sans jeton", false, "servi sans jeton");
            } catch (Exception e) {
                String message = String.valueOf(e.getMessage());
                check("refus sans jeton", message.contains("exige un jeton de pont") || message.contains("AccessControlException"),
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
