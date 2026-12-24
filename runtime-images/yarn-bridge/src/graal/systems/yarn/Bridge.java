// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.ipc.Server;
import org.apache.hadoop.yarn.api.ApplicationClientProtocol;
import org.apache.hadoop.yarn.ipc.YarnRPC;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

/**
 * graal’s YARN bridge (ADR 0054): an emulated ResourceManager, served by Hadoop’s own RPC server
 * (protobuf, SASL), on {@code GRAAL_YARN_BRIDGE_PORT} (8032 by default).
 *
 * <p>Configuration (environment, no secret value in the arguments): {@code GRAAL_YARN_TOKEN_KEY}
 * (mandatory, ≥ 32 bytes, the same as graal-api), {@code GRAAL_API_INTERNAL_URL} (mandatory),
 * {@code GRAAL_YARN_BRIDGE_PORT}, {@code GRAAL_YARN_BRIDGE_HANDLERS} (8), {@code GRAAL_YARN_MAX_MEMORY_MB}
 * (4096) and {@code GRAAL_YARN_MAX_VCORES} (2) — the LimitRange of a run container (ADR 0018).</p>
 */
public final class Bridge {

    private static final Logger LOG = Logger.getLogger(Bridge.class.getName());
    private static volatile BridgeTokens tokens;

    private Bridge() {
    }

    static BridgeTokens tokens() {
        return tokens;
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v.trim();
    }

    /** The emulated MapReduce history server (see {@link HistoryService}). */
    public static Server startHistory(String apiUrl, String bindHost, int port, int handlers) {
        Configuration conf = new Configuration();
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        YarnRPC rpc = YarnRPC.create(conf);
        Server server = rpc.getServer(org.apache.hadoop.mapreduce.v2.api.HSClientProtocol.class,
                new HistoryService(new GraalApi(apiUrl)).proxy(), new InetSocketAddress(bindHost, port), conf,
                new GraalYarnSecretManager(tokens), handlers);
        server.start();
        LOG.info("emulated MapReduce history listening on " + bindHost + ":" + server.getPort());
        return server;
    }

    /**
     * The distributed mode (ADR 0054, phase 2): the emulated scheduler ({@code ApplicationMasterProtocol}, AMRMToken)
     * and the HTTP endpoint of the emulated NodeManagers (one per run pod). Without a key, neither one accepts
     * anything (no token can be verified).
     */
    public static void startDistributed(String apiUrl, byte[] key, String bindHost, int schedulerPort, int nodesPort,
                                        int handlers, int maxMb, int maxVcores, int maxContainers) throws java.io.IOException {
        Configuration conf = new Configuration();
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        conf.setInt("ipc.maximum.data.length", 64 * 1024 * 1024);
        YarnAppStore.init(new GraalApi(apiUrl), key);
        SchedulerService.AmrmSecretManager amrm = new SchedulerService.AmrmSecretManager(key);
        SchedulerService scheduler = new SchedulerService(new GraalApi(apiUrl), key, maxMb, maxVcores, maxContainers);
        Server server = YarnRPC.create(conf).getServer(org.apache.hadoop.yarn.api.ApplicationMasterProtocol.class,
                scheduler.proxy(), new InetSocketAddress(bindHost, schedulerPort), conf, amrm, handlers);
        server.start();
        LOG.info("emulated scheduler (ApplicationMasterProtocol) listening on " + bindHost + ":" + server.getPort());
        new NodeService(key, amrm, env("GRAAL_YARN_SCHEDULER_ADDRESS", "graal-yarn-bridge:" + schedulerPort))
                .start(bindHost, nodesPort);
    }

    /** Without a key: the bridge listens anyway and refuses every call, saying so (healthy pod, feature off). */
    public static Server start(String apiUrl, byte[] key, String bindHost, int port, int handlers, int maxMb, int maxVcores) {
        tokens = key == null ? null : new BridgeTokens(key);
        Configuration conf = new Configuration();
        // The bridge only accepts tokens (SIMPLE is refused by ClientService); no Hadoop service
        // authorization: graal-api decides, under the identity of the token.
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        conf.setInt("ipc.maximum.data.length", 64 * 1024 * 1024);
        YarnRPC rpc = YarnRPC.create(conf);
        ClientService service = new ClientService(new GraalApi(apiUrl), maxMb, maxVcores);
        Server server = rpc.getServer(ApplicationClientProtocol.class, service.proxy(),
                new InetSocketAddress(bindHost, port), conf, new GraalYarnSecretManager(tokens), handlers);
        server.start();
        LOG.info("graal YARN bridge listening on " + bindHost + ":" + server.getPort() + " → " + apiUrl);
        return server;
    }

    public static void main(String[] args) throws Exception {
        String key = System.getenv("GRAAL_YARN_TOKEN_KEY");
        String api = System.getenv("GRAAL_API_INTERNAL_URL");
        byte[] raw = key == null ? null : key.getBytes(StandardCharsets.UTF_8);
        if (raw != null && raw.length > 0 && raw.length < 32) {
            System.err.println("GRAAL_YARN_TOKEN_KEY too short (32 bytes at least): the bridge does not start.");
            System.exit(2);
        }
        if (raw == null || raw.length == 0) {
            LOG.severe("GRAAL_YARN_TOKEN_KEY missing: the bridge listens but REFUSES every call (no token can be "
                    + "verified). Set YARN_BRIDGE_TOKEN_KEY in the vault (ADR 0054).");
            raw = null;
        }
        if (api == null || api.isBlank()) {
            System.err.println("GRAAL_API_INTERNAL_URL missing: the bridge does not start.");
            System.exit(2);
        }
        Server server = start(api, raw, env("GRAAL_YARN_BRIDGE_BIND", "0.0.0.0"),
                Integer.parseInt(env("GRAAL_YARN_BRIDGE_PORT", "8032")),
                Integer.parseInt(env("GRAAL_YARN_BRIDGE_HANDLERS", "8")),
                Integer.parseInt(env("GRAAL_YARN_MAX_MEMORY_MB", "4096")),
                Integer.parseInt(env("GRAAL_YARN_MAX_VCORES", "2")));
        startHistory(api, env("GRAAL_YARN_BRIDGE_BIND", "0.0.0.0"), Integer.parseInt(env("GRAAL_YARN_HISTORY_PORT", "10020")),
                Integer.parseInt(env("GRAAL_YARN_BRIDGE_HANDLERS", "8")));
        startDistributed(api, raw, env("GRAAL_YARN_BRIDGE_BIND", "0.0.0.0"),
                Integer.parseInt(env("GRAAL_YARN_SCHEDULER_PORT", "8030")),
                Integer.parseInt(env("GRAAL_YARN_NODES_PORT", "8031")),
                Integer.parseInt(env("GRAAL_YARN_BRIDGE_HANDLERS", "8")),
                Integer.parseInt(env("GRAAL_YARN_MAX_MEMORY_MB", "4096")),
                Integer.parseInt(env("GRAAL_YARN_MAX_VCORES", "2")),
                Integer.parseInt(env("GRAAL_YARN_MAX_CONTAINERS", "8")));
        server.join();
    }
}
