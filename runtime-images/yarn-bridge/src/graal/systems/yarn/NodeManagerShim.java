// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileStatus;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.LocalDirAllocator;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.ipc.Server;
import org.apache.hadoop.mapred.ShuffleHandler;
import org.apache.hadoop.mapreduce.jobhistory.JobHistoryParser;
import org.apache.hadoop.security.token.SecretManager;
import org.apache.hadoop.util.RunJar;
import org.apache.hadoop.yarn.api.ContainerManagementProtocol;
import org.apache.hadoop.yarn.api.protocolrecords.GetContainerStatusesRequest;
import org.apache.hadoop.yarn.api.protocolrecords.GetContainerStatusesResponse;
import org.apache.hadoop.yarn.api.protocolrecords.StartContainerRequest;
import org.apache.hadoop.yarn.api.protocolrecords.StartContainersRequest;
import org.apache.hadoop.yarn.api.protocolrecords.StartContainersResponse;
import org.apache.hadoop.yarn.api.protocolrecords.StopContainersRequest;
import org.apache.hadoop.yarn.api.protocolrecords.StopContainersResponse;
import org.apache.hadoop.yarn.api.records.ApplicationId;
import org.apache.hadoop.yarn.api.records.ContainerExitStatus;
import org.apache.hadoop.yarn.api.records.ContainerId;
import org.apache.hadoop.yarn.api.records.ContainerLaunchContext;
import org.apache.hadoop.yarn.api.records.ContainerState;
import org.apache.hadoop.yarn.api.records.ContainerStatus;
import org.apache.hadoop.yarn.api.records.LocalResource;
import org.apache.hadoop.yarn.api.records.LocalResourceType;
import org.apache.hadoop.yarn.api.records.SerializedException;
import org.apache.hadoop.yarn.api.records.impl.pb.ContainerLaunchContextPBImpl;
import org.apache.hadoop.yarn.exceptions.YarnException;
import org.apache.hadoop.yarn.ipc.YarnRPC;
import org.apache.hadoop.yarn.proto.YarnProtos;
import org.apache.hadoop.yarn.security.ContainerTokenIdentifier;
import org.apache.hadoop.yarn.security.NMTokenIdentifier;
import org.apache.hadoop.yarn.server.api.ApplicationInitializationContext;
import org.apache.hadoop.yarn.server.api.AuxiliaryLocalPathHandler;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The emulated NodeManager of ONE run pod (ADR 0054, phase 2): it registers with the bridge, serves
 * {@code ContainerManagementProtocol} (port 8040, SASL TOKEN by NMToken, application key) and the MapReduce
 * shuffle service (Hadoop’s {@code ShuffleHandler}, port 13562), localizes the container resources
 * from S3A and launches its command as a NodeManager would: {@code launch_container.sh}, variables
 * {@code CONTAINER_ID}, {@code NM_HOST}…, {@code container_tokens} file.
 *
 * <p>The {@code am} pod (main pod of the run) launches the ApplicationMaster that the bridge entrusts to it; its exit
 * code is the outcome of the application (0: SUCCEEDED) and its last {@code GRAAL_RUN_RESULTS} line carries the
 * MapReduce counters read back from the job history. The {@code c<N>} pods each carry ONE container and
 * stay alive until the end of the application (the shuffle reads their outputs).</p>
 *
 * <p>Environment (run Secret and downward API, never as arguments): {@code GRAAL_YARN_APPLICATION_ID},
 * {@code GRAAL_YARN_SLOT}, {@code GRAAL_YARN_BRIDGE_URL}, {@code GRAAL_YARN_NM_TOKEN}, {@code GRAAL_YARN_NM_KEY},
 * {@code GRAAL_YARN_SCHEDULER_ADDRESS}, {@code POD_IP}, {@code GRAAL_YARN_MEMORY_MB}, {@code GRAAL_YARN_VCORES},
 * {@code AWS_*}. None of these variables is passed on to the containers, except the S3 credentials.</p>
 */
public final class NodeManagerShim implements InvocationHandler {

    static final int SHUFFLE_PORT = 13562;
    private static final Pattern EXPANSION = Pattern.compile("\\{\\{([A-Za-z_][A-Za-z0-9_]*)}}");

    private final String applicationId;
    private final String slot;
    private final String podIp;
    private final byte[] nmKey;
    private final File base;
    private final File localDir;
    private final File logDir;
    private final File confDir;
    private final Configuration storage;
    private final Map<ContainerId, Running> containers = new ConcurrentHashMap<>();
    private final Bridge bridge;
    private ShuffleHandler shuffle;
    /** The MapReduce job configuration (job.xml), read BEFORE the ApplicationMaster cleans up the staging. */
    private volatile Configuration jobConf;
    private volatile boolean shuffleInitialized;

    /** A container launched in this pod. */
    static final class Running {
        final ContainerId id;
        final Process process;
        final File logs;
        volatile Integer exitCode;
        volatile boolean stopped;

        Running(ContainerId id, Process process, File logs) {
            this.id = id;
            this.process = process;
            this.logs = logs;
        }
    }

    /** The calls to the bridge’s NodeManagers endpoint. */
    static final class Bridge {
        final String url;
        final String token;
        final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        Bridge(String url, String token) {
            this.url = url.replaceAll("/+$", "");
            this.token = token;
        }

        JsonNode call(String method, String path, JsonNode body) throws IOException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(this.url + path)).timeout(Duration.ofSeconds(30))
                    .header("X-Graal-NM-Token", this.token).header("Accept", "application/json");
            if (body != null) {
                b.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(GraalApi.JSON.writeValueAsString(body)));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            try {
                HttpResponse<String> r = this.http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                JsonNode n = r.body() == null || r.body().isBlank() ? GraalApi.JSON.createObjectNode() : GraalApi.JSON.readTree(r.body());
                if (r.statusCode() == 410) {
                    return n;
                }
                if (r.statusCode() / 100 != 2) {
                    throw new IOException("bridge: HTTP " + r.statusCode() + " " + n.path("message").asText(""));
                }
                return n;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("call to the bridge interrupted", e);
            }
        }
    }

    NodeManagerShim(String applicationId, String slot, String podIp, byte[] nmKey, Bridge bridge) throws IOException {
        this.applicationId = applicationId;
        this.slot = slot;
        this.podIp = podIp;
        this.nmKey = nmKey;
        this.bridge = bridge;
        this.base = new File(System.getenv().getOrDefault("GRAAL_YARN_WORKDIR", "/tmp/graal-nm"));
        this.localDir = new File(this.base, "local");
        this.logDir = new File(this.base, "logs");
        this.confDir = new File(this.base, "conf");
        Files.createDirectories(this.localDir.toPath());
        Files.createDirectories(this.logDir.toPath());
        Files.createDirectories(this.confDir.toPath());
        this.storage = new Configuration();
        LocalReplay.storage(this.storage);
        writeConf();
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v.trim();
    }

    /** The HADOOP_CONF_DIR of the containers: S3A (credentials through the environment) and the bridge scheduler. */
    private void writeConf() throws IOException {
        StringBuilder core = new StringBuilder();
        for (Map.Entry<String, String> e : this.storage) {
            if (e.getKey().startsWith("fs.s3a.") && !e.getKey().endsWith(".key") && !e.getKey().endsWith(".secret.key")
                    && !e.getKey().equals("fs.s3a.aws.credentials.provider")) {
                core.append(prop(e.getKey(), this.storage.get(e.getKey()), false));
            }
        }
        // S3 credentials: the container environment (AWS_*, S3A default chain, SDK v1 or v2 depending on
        // the hadoop-aws version of the application), never written to a file
        core.append(prop("hadoop.security.token.service.use_ip", "false", false));
        Files.writeString(new File(this.confDir, "core-site.xml").toPath(), doc(core.toString()));
        String scheduler = env("GRAAL_YARN_SCHEDULER_ADDRESS", "graal-yarn-bridge:8030");
        StringBuilder yarn = new StringBuilder();
        yarn.append(prop("yarn.resourcemanager.scheduler.address", scheduler, true));
        yarn.append(prop("yarn.resourcemanager.address", env("GRAAL_YARN_RM_ADDRESS", scheduler.replaceAll(":\\d+$", ":8032")), true));
        yarn.append(prop("yarn.nodemanager.aux-services", ShuffleHandler.MAPREDUCE_SHUFFLE_SERVICEID, false));
        // no RM web proxy: the filter of the ApplicationMaster interface gets a valid address
        yarn.append(prop("yarn.resourcemanager.webapp.address", scheduler.replaceAll(":\\d+$", ":8088"), true));
        yarn.append(prop("yarn.web-proxy.address", scheduler.replaceAll(":\\d+$", ":8088"), true));
        Files.writeString(new File(this.confDir, "yarn-site.xml").toPath(), doc(yarn.toString()));
        Files.writeString(new File(this.confDir, "mapred-site.xml").toPath(), doc(""));
    }

    private static String prop(String name, String value, boolean end) {
        return "  <property><name>" + YarnXml.esc(name) + "</name><value>" + YarnXml.esc(value) + "</value>"
                + (end ? "<final>true</final>" : "") + "</property>\n";
    }

    private static String doc(String body) {
        return "<?xml version=\"1.0\"?>\n<configuration>\n" + body + "</configuration>\n";
    }

    // ── ContainerManagementProtocol ─────────────────────────────────────────────────────────────────

    /** NMTokens: password = HMAC(application key, identifier); a token of another application is refused. */
    final class NmSecretManager extends SecretManager<NMTokenIdentifier> {
        @Override
        protected byte[] createPassword(NMTokenIdentifier id) {
            return YarnKeys.hmac(NodeManagerShim.this.nmKey, id.getBytes());
        }

        @Override
        public byte[] retrievePassword(NMTokenIdentifier id) throws InvalidToken {
            if (id.getApplicationAttemptId() == null
                    || !NodeManagerShim.this.applicationId.equals(id.getApplicationAttemptId().getApplicationId().toString())) {
                throw new InvalidToken("NMToken of another application");
            }
            return YarnKeys.hmac(NodeManagerShim.this.nmKey, id.getBytes());
        }

        @Override
        public NMTokenIdentifier createIdentifier() {
            return new NMTokenIdentifier();
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            switch (method.getName()) {
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return "NodeManagerShim";
            }
        }
        switch (method.getName()) {
            case "startContainers": return start((StartContainersRequest) args[0]);
            case "stopContainers": return stop((StopContainersRequest) args[0]);
            case "getContainerStatuses": return statuses((GetContainerStatusesRequest) args[0]);
            default:
                throw new YarnException(method.getName() + " is not supported by the graal emulated NodeManager");
        }
    }

    private StartContainersResponse start(StartContainersRequest request) {
        List<ContainerId> ok = new ArrayList<>();
        Map<ContainerId, SerializedException> failed = new HashMap<>();
        for (StartContainerRequest scr : request.getStartContainerRequests()) {
            ContainerTokenIdentifier ctid = null;
            try {
                ctid = verify(scr.getContainerToken());
                ContainerLaunchContext clc = scr.getContainerLaunchContext();
                ByteBuffer shuffleData = clc.getServiceData() == null ? null
                        : clc.getServiceData().get(ShuffleHandler.MAPREDUCE_SHUFFLE_SERVICEID);
                if (shuffleData != null && !this.shuffleInitialized) {
                    this.shuffle.initializeApplication(new ApplicationInitializationContext(ctid.getApplicationSubmitter(),
                            ctid.getContainerID().getApplicationAttemptId().getApplicationId(), shuffleData.duplicate()));
                    this.shuffleInitialized = true;
                }
                launch(ctid.getContainerID(), ctid.getApplicationSubmitter(), clc, null, false, 0);
                ok.add(ctid.getContainerID());
            } catch (Exception e) {
                System.err.println("graal-nm: container refused: " + e);
                if (ctid != null) {
                    failed.put(ctid.getContainerID(), SerializedException.newInstance(e));
                }
            }
        }
        Map<String, ByteBuffer> meta = new HashMap<>();
        meta.put(ShuffleHandler.MAPREDUCE_SHUFFLE_SERVICEID, this.shuffle.getMetaData());
        return StartContainersResponse.newInstance(meta, ok, failed);
    }

    private ContainerTokenIdentifier verify(org.apache.hadoop.yarn.api.records.Token token) throws IOException, YarnException {
        if (token == null) {
            throw new YarnException("missing container token");
        }
        byte[] identifier = new byte[token.getIdentifier().remaining()];
        token.getIdentifier().duplicate().get(identifier);
        byte[] password = new byte[token.getPassword().remaining()];
        token.getPassword().duplicate().get(password);
        if (!MessageDigest.isEqual(password, YarnKeys.hmac(this.nmKey, identifier))) {
            throw new YarnException("invalid container token");
        }
        ContainerTokenIdentifier id = new ContainerTokenIdentifier();
        id.readFields(new DataInputStream(new ByteArrayInputStream(identifier)));
        if (!this.applicationId.equals(id.getContainerID().getApplicationAttemptId().getApplicationId().toString())) {
            throw new YarnException("container token of another application");
        }
        if (id.getNmHostAddress() == null || !id.getNmHostAddress().startsWith(this.podIp + ":")) {
            throw new YarnException("container token of another node (" + id.getNmHostAddress() + ")");
        }
        return id;
    }

    private StopContainersResponse stop(StopContainersRequest request) {
        List<ContainerId> ok = new ArrayList<>();
        for (ContainerId id : request.getContainerIds()) {
            Running r = this.containers.get(id);
            if (r != null) {
                r.stopped = true;
                kill(r.process);
            }
            ok.add(id);
        }
        return StopContainersResponse.newInstance(ok, new HashMap<>());
    }

    private GetContainerStatusesResponse statuses(GetContainerStatusesRequest request) {
        List<ContainerStatus> out = new ArrayList<>();
        Map<ContainerId, SerializedException> failed = new HashMap<>();
        for (ContainerId id : request.getContainerIds()) {
            Running r = this.containers.get(id);
            if (r == null) {
                failed.put(id, SerializedException.newInstance(new YarnException("unknown container on this node")));
            } else if (r.exitCode == null) {
                out.add(ContainerStatus.newInstance(id, ContainerState.RUNNING, "", ContainerExitStatus.INVALID));
            } else {
                out.add(ContainerStatus.newInstance(id, ContainerState.COMPLETE, "", r.exitCode));
            }
        }
        return GetContainerStatusesResponse.newInstance(out, failed);
    }

    static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroy);
        p.destroy();
        try {
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Launching a container ───────────────────────────────────────────────────────────────────────

    Running launch(ContainerId cid, String user, ContainerLaunchContext clc, byte[] credentials, boolean am, long submitTime)
            throws IOException {
        ApplicationId app = cid.getApplicationAttemptId().getApplicationId();
        File userDir = new File(this.localDir, "usercache/" + safe(user));
        File appDir = new File(userDir, "appcache/" + app);
        File work = new File(appDir, cid.toString());
        File logs = new File(this.logDir, app + "/" + cid);
        Files.createDirectories(work.toPath());
        // like a NodeManager: the container tmp (-Djava.io.tmpdir=$PWD/tmp of MapReduce and Spark)
        Files.createDirectories(new File(work, "tmp").toPath());
        Files.createDirectories(logs.toPath());
        localize(clc, work);
        byte[] tokens = credentials;
        if (tokens == null && clc.getTokens() != null) {
            tokens = new byte[clc.getTokens().remaining()];
            clc.getTokens().duplicate().get(tokens);
        }
        File tokenFile = new File(work, "container_tokens");
        Files.write(tokenFile.toPath(), tokens == null ? new byte[0] : tokens);

        Map<String, String> envs = new LinkedHashMap<>();
        String javaHome = env("JAVA_HOME", "/opt/java/openjdk");
        String hadoop = env("HADOOP_HOME", "/opt/hadoop");
        envs.put("JAVA_HOME", javaHome);
        envs.put("HADOOP_HOME", hadoop);
        envs.put("HADOOP_COMMON_HOME", hadoop);
        envs.put("HADOOP_HDFS_HOME", hadoop);
        envs.put("HADOOP_YARN_HOME", hadoop);
        envs.put("HADOOP_MAPRED_HOME", hadoop);
        envs.put("HADOOP_CONF_DIR", this.confDir.getAbsolutePath());
        envs.put("PATH", javaHome + "/bin:" + hadoop + "/bin:/usr/local/bin:/usr/bin:/bin");
        envs.put("LANG", "C.UTF-8");
        for (String k : new String[]{"AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_ENDPOINT_URL", "AWS_DEFAULT_REGION",
                "AWS_REGION", "TZ"}) {
            String v = System.getenv(k);
            if (v != null) {
                envs.put(k, v);
            }
        }
        if (!envs.containsKey("AWS_REGION")) {
            envs.put("AWS_REGION", env("AWS_DEFAULT_REGION", "us-east-1"));
        }
        if (clc.getEnvironment() != null) {
            for (Map.Entry<String, String> e : clc.getEnvironment().entrySet()) {
                envs.put(e.getKey(), expand(e.getValue()));
            }
        }
        // what the NodeManager sets itself, whatever the container asks
        envs.put("CONTAINER_ID", cid.toString());
        envs.put("NM_HOST", this.podIp);
        envs.put("NM_PORT", String.valueOf(SchedulerService.NM_PORT));
        envs.put("NM_HTTP_PORT", "8042");
        envs.put("NM_AUX_SERVICE_" + ShuffleHandler.MAPREDUCE_SHUFFLE_SERVICEID,
                Base64.getEncoder().encodeToString(bytes(this.shuffle.getMetaData())));
        envs.put("LOCAL_DIRS", appDir.getAbsolutePath());
        envs.put("LOCAL_USER_DIRS", userDir.getAbsolutePath());
        envs.put("LOG_DIRS", logs.getAbsolutePath());
        envs.put("USER", user);
        envs.put("LOGNAME", user);
        envs.put("HOME", work.getAbsolutePath());
        envs.put("PWD", work.getAbsolutePath());
        envs.put("HADOOP_TOKEN_FILE_LOCATION", tokenFile.getAbsolutePath());
        envs.put("SPARK_LOCAL_IP", this.podIp);
        envs.put("SPARK_LOCAL_HOSTNAME", this.podIp);
        envs.put("SPARK_USER", user);
        if (am) {
            envs.put("APP_SUBMIT_TIME_ENV", String.valueOf(submitTime));
            envs.put("MAX_APP_ATTEMPTS", "1");
        }
        StringBuilder script = new StringBuilder("#!/bin/bash\n");
        for (Map.Entry<String, String> e : envs.entrySet()) {
            if (!e.getKey().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                continue;
            }
            script.append("export ").append(e.getKey()).append("=\"").append(shellDq(e.getValue())).append("\"\n");
        }
        StringBuilder cmd = new StringBuilder();
        for (String c : clc.getCommands()) {
            cmd.append(expand(c.replace("<LOG_DIR>", logs.getAbsolutePath()).replace("<ADD_OPENS>", addOpens()))).append(' ');
        }
        script.append("cd \"").append(shellDq(work.getAbsolutePath())).append("\"\n");
        script.append("exec /bin/bash -c \"").append(shellDq(cmd.toString().trim())).append("\"\n");
        File launcher = new File(work, "launch_container.sh");
        Files.writeString(launcher.toPath(), script.toString());
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", launcher.getAbsolutePath()).directory(work)
                .redirectOutput(new File(logs, "launch.out")).redirectErrorStream(true);
        // the environment of the NodeManager (registration token, application key) is NEVER inherited
        pb.environment().clear();
        pb.environment().put("PATH", envs.get("PATH"));
        System.out.println("graal-nm: launching " + cid + (am ? " (ApplicationMaster)" : "") + ": " + cmd.toString().trim());
        Process p = pb.start();
        Running r = new Running(cid, p, logs);
        this.containers.put(cid, r);
        Thread waiter = new Thread(() -> {
            int code;
            try {
                code = p.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                code = ContainerExitStatus.ABORTED;
            }
            if (r.stopped) {
                code = ContainerExitStatus.KILLED_BY_APPMASTER;
            }
            r.exitCode = code;
            System.out.println("graal-nm: container " + cid + " finished, code " + code);
            tail(logs);
            try {
                ObjectNode body = GraalApi.JSON.createObjectNode();
                body.put("container_id", cid.toString());
                body.put("exit_code", code);
                body.put("diagnostics", code == 0 || r.stopped ? "" : "exit code " + code);
                this.bridge.call("POST", "/v1/nodes/" + this.applicationId + "/" + this.slot + "/exit", body);
            } catch (IOException e) {
                System.err.println("graal-nm: container end not reported to the bridge: " + e.getMessage());
            }
        }, "container-" + cid);
        waiter.setDaemon(true);
        waiter.start();
        return r;
    }

    /**
     * {@code <ADD_OPENS>} (Hadoop 3.4, ApplicationConstants): empty on Java 11; on Java 17 and later, the
     * {@code --add-opens} that a NodeManager sets for MapReduce and Spark.
     */
    static String addOpens() {
        if (Runtime.version().feature() < 17) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String m : new String[]{"java.base/java.lang", "java.base/java.lang.invoke", "java.base/java.lang.reflect",
                "java.base/java.io", "java.base/java.net", "java.base/java.nio", "java.base/java.util",
                "java.base/java.util.concurrent", "java.base/java.util.concurrent.atomic", "java.base/sun.nio.ch",
                "java.base/sun.nio.cs", "java.base/sun.security.action", "java.base/sun.util.calendar"}) {
            sb.append("--add-opens=").append(m).append("=ALL-UNNAMED ");
        }
        return sb.toString().trim();
    }

    static byte[] bytes(ByteBuffer b) {
        byte[] out = new byte[b.remaining()];
        b.duplicate().get(out);
        return out;
    }

    static String safe(String s) {
        return s == null || s.isBlank() ? "graal" : s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static String shellDq(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`");
    }

    /** {@code {{VAR}}} → {@code $VAR}, {@code <CPS>} → {@code :} (ApplicationConstants, Linux side). */
    static String expand(String s) {
        if (s == null) {
            return "";
        }
        Matcher m = EXPANSION.matcher(s.replace("<CPS>", ":"));
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement("$" + m.group(1)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private void localize(ContainerLaunchContext clc, File work) throws IOException {
        if (clc.getLocalResources() == null) {
            return;
        }
        for (Map.Entry<String, LocalResource> e : clc.getLocalResources().entrySet()) {
            LocalResource lr = e.getValue();
            Path src;
            try {
                src = lr.getResource().toPath();
            } catch (java.net.URISyntaxException ex) {
                throw new IOException("unreadable resource: " + e.getKey(), ex);
            }
            String link = e.getKey();
            if (link.contains("..") || link.startsWith("/")) {
                throw new IOException("resource name refused: " + link);
            }
            File target = new File(work, link);
            Files.createDirectories(target.getParentFile().toPath());
            FileSystem fs = src.getFileSystem(this.storage);
            LocalResourceType type = lr.getType() == null ? LocalResourceType.FILE : lr.getType();
            if (type == LocalResourceType.FILE) {
                fs.copyToLocalFile(false, src, new Path(target.toURI()), true);
                continue;
            }
            File tmp = new File(work, ".graal-" + target.getName() + "-" + src.getName());
            fs.copyToLocalFile(false, src, new Path(tmp.toURI()), true);
            Files.createDirectories(target.toPath());
            String lower = src.getName().toLowerCase();
            if (type == LocalResourceType.PATTERN && lower.endsWith(".jar")) {
                Pattern pattern = lr.getPattern() == null ? Pattern.compile("(?:classes/|lib/).*") : Pattern.compile(lr.getPattern());
                RunJar.unJar(tmp, target, pattern);
                Files.move(tmp.toPath(), new File(target, target.getName()).toPath());
            } else {
                if (lower.endsWith(".jar") || lower.endsWith(".zip")) {
                    org.apache.hadoop.fs.FileUtil.unZip(tmp, target);
                } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".tar")) {
                    org.apache.hadoop.fs.FileUtil.unTar(tmp, target);
                } else {
                    Files.move(tmp.toPath(), new File(target, src.getName()).toPath());
                }
                Files.deleteIfExists(tmp.toPath());
            }
        }
    }

    private static void tail(File logs) {
        File[] files = logs.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!f.isFile() || f.length() == 0) {
                continue;
            }
            try {
                List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
                int from = Math.max(0, lines.size() - 40);
                int shown = 0;
                // warnings and errors first (the cause is rarely in the last lines)
                for (int i = 0; i < from && shown < 60; i++) {
                    String l = lines.get(i);
                    if (l.contains(" ERROR ") || l.contains(" WARN ") || l.contains("Exception") || l.startsWith("Caused by")) {
                        System.out.println("  [" + f.getName() + ":" + (i + 1) + "] " + l);
                        shown++;
                    }
                }
                for (String l : lines.subList(from, lines.size())) {
                    System.out.println("  [" + f.getName() + "] " + l);
                }
            } catch (IOException | RuntimeException e) {
                // binary or unreadable log: ignored
            }
        }
    }

    // ── Startup ─────────────────────────────────────────────────────────────────────────────────────

    private Server startServices() throws Exception {
        Configuration conf = new Configuration();
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        conf.setInt(ShuffleHandler.SHUFFLE_PORT_CONFIG_KEY, SHUFFLE_PORT);
        conf.set("yarn.nodemanager.local-dirs", this.localDir.getAbsolutePath());
        this.shuffle = new ShuffleHandler();
        LocalDirAllocator dirs = new LocalDirAllocator("yarn.nodemanager.local-dirs");
        Configuration dirConf = conf;
        this.shuffle.setAuxiliaryLocalPathHandler(new AuxiliaryLocalPathHandler() {
            @Override
            public Path getLocalPathForRead(String path) throws IOException {
                return dirs.getLocalPathToRead(path, dirConf);
            }

            @Override
            public Path getLocalPathForWrite(String path) throws IOException {
                return dirs.getLocalPathForWrite(path, dirConf);
            }

            @Override
            public Path getLocalPathForWrite(String path, long size) throws IOException {
                return dirs.getLocalPathForWrite(path, size, dirConf);
            }

            @Override
            public Iterable<Path> getAllLocalPathsForRead(String path) throws IOException {
                return dirs.getAllLocalPathsToRead(path, dirConf);
            }
        });
        this.shuffle.init(conf);
        this.shuffle.start();
        Server server = YarnRPC.create(conf).getServer(ContainerManagementProtocol.class,
                Proxy.newProxyInstance(ContainerManagementProtocol.class.getClassLoader(),
                        new Class<?>[]{ContainerManagementProtocol.class}, this),
                new InetSocketAddress("0.0.0.0", SchedulerService.NM_PORT), conf, new NmSecretManager(), 4);
        server.start();
        System.out.println("graal-nm: emulated NodeManager of " + this.applicationId + " (pod " + this.slot + ") on "
                + this.podIp + ":" + SchedulerService.NM_PORT + ", shuffle " + SHUFFLE_PORT);
        return server;
    }

    private void register() throws IOException, InterruptedException {
        ObjectNode body = GraalApi.JSON.createObjectNode();
        body.put("host", this.podIp);
        body.put("port", SchedulerService.NM_PORT);
        body.put("memory_mb", Integer.parseInt(env("GRAAL_YARN_MEMORY_MB", "0")));
        body.put("vcores", Integer.parseInt(env("GRAAL_YARN_VCORES", "1")));
        IOException last = null;
        for (int i = 0; i < 60; i++) {
            try {
                this.bridge.call("POST", "/v1/nodes/" + this.applicationId + "/" + this.slot + "/register", body);
                return;
            } catch (IOException e) {
                last = e;
                Thread.sleep(2000);
            }
        }
        throw new IOException("registration with the bridge impossible", last);
    }

    /** job.xml of the application (MapReduce), reread as long as the staging exists: it says where the history will be written. */
    private void preloadJobConf(JsonNode description) {
        if (description == null || !"MAPREDUCE".equalsIgnoreCase(description.path("type").asText(""))) {
            return;
        }
        for (JsonNode r : description.path("am").path("resources")) {
            if (!"job.xml".equals(r.path("name").asText())) {
                continue;
            }
            try {
                Path p = new Path(r.path("url").asText());
                Configuration job = new Configuration(false);
                try (InputStream in = p.getFileSystem(this.storage).open(p)) {
                    job.addResource(in);
                    job.size();
                }
                this.jobConf = job;
            } catch (Exception e) {
                System.out.println("graal: unreadable job.xml (" + e + ")");
            }
        }
    }

    /** The pod loop: work entrusted, wait, end. Returns the pod exit code. */
    int loop(JsonNode description) throws Exception {
        preloadJobConf(description);
        Server server = startServices();
        register();
        long lastContact = System.currentTimeMillis();
        Running am = null;
        String finalStatus = "UNDEFINED";
        String diagnostics = "";
        while (true) {
            JsonNode work;
            try {
                work = this.bridge.call("GET", "/v1/nodes/" + this.applicationId + "/" + this.slot + "/work", null);
                lastContact = System.currentTimeMillis();
            } catch (IOException e) {
                if (System.currentTimeMillis() - lastContact > 300_000) {
                    System.err.println("graal-nm: bridge unreachable for 5 min: stopping (" + e.getMessage() + ")");
                    break;
                }
                Thread.sleep(3000);
                continue;
            }
            String action = work.path("action").asText("wait");
            if ("launch".equals(action) && am == null) {
                ContainerLaunchContext clc = new ContainerLaunchContextPBImpl(YarnProtos.ContainerLaunchContextProto
                        .parseFrom(Base64.getDecoder().decode(work.path("launch_context").asText())));
                byte[] creds = Base64.getDecoder().decode(work.path("credentials").asText());
                am = launch(ContainerId.fromString(work.path("container_id").asText()), work.path("user").asText(),
                        clc, creds, true, work.path("submit_time").asLong());
            } else if ("exit".equals(action)) {
                finalStatus = work.path("final_status").asText("UNDEFINED");
                diagnostics = work.path("diagnostics").asText("");
                break;
            }
            Thread.sleep(2000);
        }
        // the ApplicationMaster ends on its own after finishApplicationMaster; the other containers are stopped
        for (Running r : this.containers.values()) {
            if (r.exitCode == null) {
                if (r == am) {
                    r.process.waitFor(120, TimeUnit.SECONDS);
                }
                if (r.process.isAlive()) {
                    r.stopped = true;
                    kill(r.process);
                }
            }
        }
        server.stop();
        this.shuffle.stop();
        if (!"am".equals(this.slot)) {
            return 0;
        }
        boolean ok = "SUCCEEDED".equals(finalStatus);
        ObjectNode results = GraalApi.JSON.createObjectNode();
        results.put("application_id", this.applicationId);
        results.put("mode", "distributed");
        results.put("succeeded", ok);
        results.put("final_status", finalStatus);
        if (!diagnostics.isEmpty()) {
            results.put("diagnostics", diagnostics.length() > 2000 ? diagnostics.substring(0, 2000) : diagnostics);
        }
        if (description != null && "MAPREDUCE".equalsIgnoreCase(description.path("type").asText(""))) {
            counters(description, results);
        }
        String line = GraalApi.JSON.writeValueAsString(results);
        System.out.println("graal: application " + this.applicationId + " finished with status " + finalStatus);
        if (line.length() < 60000) {
            System.out.println("GRAAL_RUN_RESULTS " + line);
        }
        return ok ? 0 : 1;
    }

    /** The job counters, read back from its history (.jhist file that the ApplicationMaster writes to S3A). */
    private void counters(JsonNode description, ObjectNode results) {
        try {
            if (this.jobConf == null) {
                return;
            }
            Configuration conf = new Configuration(this.storage);
            for (Map.Entry<String, String> e : this.jobConf) {
                if (!e.getKey().startsWith("fs.s3a.")) {
                    conf.set(e.getKey(), e.getValue());
                }
            }
            LocalReplay.storage(conf);
            String staging = conf.get("yarn.app.mapreduce.am.staging-dir", "/tmp/hadoop-yarn/staging");
            String intermediate = conf.get("mapreduce.jobhistory.intermediate-done-dir", staging + "/history/done_intermediate");
            String user = conf.get("mapreduce.job.user.name", "");
            String jobId = this.applicationId.replace("application_", "job_");
            Path dir = new Path(intermediate + "/" + user);
            FileSystem hfs = dir.getFileSystem(conf);
            Path jhist = null;
            for (int i = 0; i < 20 && jhist == null; i++) {
                if (hfs.exists(dir)) {
                    for (FileStatus st : hfs.listStatus(dir)) {
                        if (st.getPath().getName().startsWith(jobId) && st.getPath().getName().endsWith(".jhist")) {
                            jhist = st.getPath();
                        }
                    }
                }
                if (jhist == null) {
                    Thread.sleep(3000);
                }
            }
            if (jhist == null) {
                System.out.println("graal: job history not found under " + dir);
                return;
            }
            JobHistoryParser.JobInfo info = new JobHistoryParser(hfs, jhist).parse();
            results.put("job_status", info.getJobStatus());
            results.put("succeeded_maps", info.getSucceededMaps());
            results.put("succeeded_reduces", info.getSucceededReduces());
            ObjectNode counters = results.putObject("counters");
            if (info.getTotalCounters() != null) {
                for (org.apache.hadoop.mapreduce.CounterGroup g : info.getTotalCounters()) {
                    ObjectNode gn = counters.putObject(g.getName());
                    for (org.apache.hadoop.mapreduce.Counter c : g) {
                        gn.put(c.getName(), c.getValue());
                    }
                }
            }
        } catch (Exception e) {
            System.out.println("graal: unreadable counters (" + e + ")");
        }
    }

    /** Main pod of the run (slot {@code am}): the application description comes from the run parameter. */
    static int runAsApplicationMasterHost(JsonNode description) throws Exception {
        return create(description.path("application_id").asText(env("GRAAL_YARN_APPLICATION_ID", "")), "am")
                .loop(description);
    }

    static NodeManagerShim create(String applicationId, String slot) throws IOException {
        String url = env("GRAAL_YARN_BRIDGE_URL", "");
        String token = env("GRAAL_YARN_NM_TOKEN", "");
        String key = env("GRAAL_YARN_NM_KEY", "");
        String ip = env("POD_IP", "");
        if (applicationId.isEmpty() || url.isEmpty() || token.isEmpty() || key.isEmpty() || ip.isEmpty()) {
            throw new IOException("Emulated NodeManager: GRAAL_YARN_APPLICATION_ID, GRAAL_YARN_BRIDGE_URL, "
                    + "GRAAL_YARN_NM_TOKEN, GRAAL_YARN_NM_KEY and POD_IP are required");
        }
        return new NodeManagerShim(applicationId, slot, ip, key.getBytes(StandardCharsets.UTF_8), new Bridge(url, token));
    }

    public static void main(String[] args) throws Exception {
        String slot = env("GRAAL_YARN_SLOT", "");
        if (!slot.matches("c[0-9]{1,4}")) {
            System.err.println("invalid GRAAL_YARN_SLOT: " + slot);
            System.exit(2);
        }
        int code;
        try {
            code = create(env("GRAAL_YARN_APPLICATION_ID", ""), slot).loop(null);
        } catch (Exception e) {
            System.err.println("graal-nm: " + e);
            code = 1;
        }
        System.exit(code);
    }
}
