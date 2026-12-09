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
 * Le pont YARN de graal (ADR 0054) : un ResourceManager émulé, servi par le serveur RPC de Hadoop lui-même
 * (protobuf, SASL), sur {@code GRAAL_YARN_BRIDGE_PORT} (8032 par défaut).
 *
 * <p>Configuration (environnement, aucune valeur secrète dans les arguments) : {@code GRAAL_YARN_TOKEN_KEY}
 * (obligatoire, ≥ 32 octets, la même que graal-api), {@code GRAAL_API_INTERNAL_URL} (obligatoire),
 * {@code GRAAL_YARN_BRIDGE_PORT}, {@code GRAAL_YARN_BRIDGE_HANDLERS} (8), {@code GRAAL_YARN_MAX_MEMORY_MB}
 * (4096) et {@code GRAAL_YARN_MAX_VCORES} (2) — la LimitRange d'un conteneur de run (ADR 0018).</p>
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

    /** Le serveur d'historique MapReduce émulé (voir {@link HistoryService}). */
    public static Server startHistory(String apiUrl, String bindHost, int port, int handlers) {
        Configuration conf = new Configuration();
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        YarnRPC rpc = YarnRPC.create(conf);
        Server server = rpc.getServer(org.apache.hadoop.mapreduce.v2.api.HSClientProtocol.class,
                new HistoryService(new GraalApi(apiUrl)).proxy(), new InetSocketAddress(bindHost, port), conf,
                new GraalYarnSecretManager(tokens), handlers);
        server.start();
        LOG.info("historique MapReduce émulé à l'écoute sur " + bindHost + ":" + server.getPort());
        return server;
    }

    /**
     * Le mode réparti (ADR 0054, phase 2) : l'ordonnanceur émulé ({@code ApplicationMasterProtocol}, AMRMToken)
     * et le guichet HTTP des NodeManagers émulés (un par pod du run). Sans clé, ni l'un ni l'autre n'accepte
     * rien (aucun jeton n'est vérifiable).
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
        LOG.info("ordonnanceur émulé (ApplicationMasterProtocol) à l'écoute sur " + bindHost + ":" + server.getPort());
        new NodeService(key, amrm, env("GRAAL_YARN_SCHEDULER_ADDRESS", "graal-yarn-bridge:" + schedulerPort))
                .start(bindHost, nodesPort);
    }

    /** Sans clé : le pont écoute quand même et refuse chaque appel en le disant (pod sain, fonction coupée). */
    public static Server start(String apiUrl, byte[] key, String bindHost, int port, int handlers, int maxMb, int maxVcores) {
        tokens = key == null ? null : new BridgeTokens(key);
        Configuration conf = new Configuration();
        // Le pont n'accepte que des jetons (SIMPLE est refusé par ClientService) ; aucune autorisation de
        // service Hadoop : c'est graal-api qui décide, sous l'identité du jeton.
        conf.set("hadoop.security.authentication", "simple");
        conf.setBoolean("hadoop.security.authorization", false);
        conf.setInt("ipc.maximum.data.length", 64 * 1024 * 1024);
        YarnRPC rpc = YarnRPC.create(conf);
        ClientService service = new ClientService(new GraalApi(apiUrl), maxMb, maxVcores);
        Server server = rpc.getServer(ApplicationClientProtocol.class, service.proxy(),
                new InetSocketAddress(bindHost, port), conf, new GraalYarnSecretManager(tokens), handlers);
        server.start();
        LOG.info("pont YARN de graal à l'écoute sur " + bindHost + ":" + server.getPort() + " → " + apiUrl);
        return server;
    }

    public static void main(String[] args) throws Exception {
        String key = System.getenv("GRAAL_YARN_TOKEN_KEY");
        String api = System.getenv("GRAAL_API_INTERNAL_URL");
        byte[] raw = key == null ? null : key.getBytes(StandardCharsets.UTF_8);
        if (raw != null && raw.length > 0 && raw.length < 32) {
            System.err.println("GRAAL_YARN_TOKEN_KEY trop courte (32 octets au moins) : le pont ne démarre pas.");
            System.exit(2);
        }
        if (raw == null || raw.length == 0) {
            LOG.severe("GRAAL_YARN_TOKEN_KEY absente : le pont écoute mais REFUSE tout appel (aucun jeton n'est "
                    + "vérifiable). Poser YARN_BRIDGE_TOKEN_KEY dans le coffre (ADR 0054).");
            raw = null;
        }
        if (api == null || api.isBlank()) {
            System.err.println("GRAAL_API_INTERNAL_URL absente : le pont ne démarre pas.");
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
