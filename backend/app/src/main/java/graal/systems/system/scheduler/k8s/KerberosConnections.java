package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A Kerberized connection ({@code hdfs}, {@code hive-metastore}, {@code kafka}) cited by a job
 * ({@code options.connections}, ADR 0105 lot H1, ADR 0114 lot K1): the run receives a Kerberos ticket, never
 * the keytab.
 *
 * <p>The keytab (the connection's secret, or the one graal-api computes for the managed KDC) is handed to the
 * run's Secret under the key {@value #KEYTAB_KEY} (vault keytab: under the rules of low-code secrets,
 * {@link LowCodeSecrets#boundSecretData} — the job's IDENTITY has {@code /secret/read}, the secret carries
 * {@code graal.systems/project} = the project and {@code lowcode-host} = the destination of the connection).
 * Only the platform's {@code kinit} init container reads it ({@code secretKeyRef}) and puts it into an
 * IN-MEMORY volume that only it and the native {@code krb5-renew} sidecar mount; the sidecar renews the
 * ticket from it before it expires, for the whole run (K1). The main container mounts only the cache and the
 * {@code krb5.conf}, READ-ONLY ({@code KRB5CCNAME}, {@code KRB5_CONFIG}): templates {@code _kerberos.ftl} and
 * {@code kerberos-ticket.sh}.</p>
 *
 * <p>The {@code krb5.conf} is rendered here, from a structured model ({@link Krb5Conf}): AES only, TCP only,
 * without DNS, and {@code [domain_realm]} of the declared hosts of the cited connections whose service
 * principal is in the run's realm.</p>
 *
 * <p>A run carries ONE Kerberos identity: two Kerberized connections with different principals are refused
 * (400). Never to a device's cluster (400), nor — for a key that LEAVES graal (vault keytab, password,
 * managed KDC) — to an untrusted infrastructure ({@code INFRASTRUCTURE_NOT_TRUSTED}, before any read).
 * ADR 0114, lot K3 (amends ADR 0088 §4): a {@code cluster-secret} identity designates a Secret of the
 * namespace of the run's infrastructure, which graal never reads; it goes through, trusted or not, on that
 * infrastructure only ({@link #inCluster}).</p>
 */
@lombok.extern.slf4j.Slf4j
@Component
public class KerberosConnections {

    /** The key of the run's Secret that carries the keytab (base64), read by the {@code kinit} init container only. */
    static final String KEYTAB_KEY = "GRAAL_KRB5_KEYTAB";
    /**
     * ADR 0114, lot K2 (PR 3): the key of the run's Secret that carries the PASSWORD of a {@code password}
     * identity (base64 of the secret's value), read by the {@code kinit} init container only ({@code
     * secretKeyRef}); the script writes it 0400 into the in-memory keytab volume and gives it to {@code kinit} on
     * its input.
     */
    static final String PASSWORD_KEY = "GRAAL_KRB5_PASSWORD";
    /** The model of the templates ({@code job.yaml.ftl}): {@code principal}, {@code krb5Conf}. */
    static final String MODEL = "kerberos";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final LowCodeSecrets secrets;

    public KerberosConnections(ObjectProvider<DataConnectionManagerInputPort> connections, LowCodeSecrets secrets) {
        this.connections = connections;
        this.secrets = secrets;
    }

    /** The tenant's MANAGED KDC (lot KG1); absent from tests that build this component by hand. */
    private ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedKdcs(ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs) {
        this.managedKdcs = managedKdcs;
    }

    /** {@code graal.kerberos.run.ticket-lifetime}: the REQUESTED ticket lifetime; {@code null}: the KDC's. */
    private java.time.Duration ticketLifetime;

    @org.springframework.beans.factory.annotation.Value("${graal.kerberos.run.ticket-lifetime:}")
    void setTicketLifetime(String lifetime) {
        this.ticketLifetime = StringUtils.isBlank(lifetime) ? null : java.time.Duration.parse(lifetime.strip());
        if (this.ticketLifetime != null && this.ticketLifetime.toSeconds() < 60) {
            throw new IllegalStateException("graal.kerberos.run.ticket-lifetime: at least 60 s (" + lifetime + ")");
        }
        if (this.ticketLifetime != null && this.ticketLifetime.toSeconds() < 300) {
            // Measured on 2026-11-24 (ADR 0114): Samba AD 4.20.6 refuses any service ticket requested with a TGT at 120 s or
            // less from its end; the sidecar renews at the latest 240 s before expiry (kerberos-ticket.sh).
            log.warn("graal.kerberos.run.ticket-lifetime = {}: below 5 min, a run talking to an Active Directory sees its "
                    + "service tickets refused ('Ticket expired' at 2 min or less from the end of the TGT) — test bench setting only", lifetime);
        }
    }

    /** A service principal as the templates render it ({@code nn/_HOST@REALM}, {@code nn/host@REALM}). */
    static final java.util.regex.Pattern SERVICE_PRINCIPAL = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}(/[A-Za-z0-9._-]{1,253})?@[A-Z0-9.-]{1,253}$");

    /** The container port of the managed KDC: the one the run's NetworkPolicy must open (after the Service translation). */
    static final int MANAGED_KDC_POD_PORT = 8888;

    /**
     * What the run receives: the keytab for the run's Secret, the principal and the {@code krb5.conf} for the
     * template — and, when it cites a Kerberized {@code hdfs} connection (lot K1, second part, 2026-11-23), its
     * namenodes ({@code hdfs://host:port}: the delegation tokens of the workers of distributed Spark) and the
     * namenode principal if it is unique ({@code dfs.namenode.kerberos.principal} of the {@code core-site.xml} of
     * each engine, {@code kerberos.hadoop.sh.ftl}).
     */
    public record Resolved(String principal, String krb5Conf, String keytab, Map<String, Object> egress,
                           List<String> namenodes, String namenodePrincipal, boolean password, ClusterSecret clusterSecret) {
        public Resolved(String principal, String krb5Conf, String keytab) {
            this(principal, krb5Conf, keytab, null);
        }

        public Resolved(String principal, String krb5Conf, String keytab, Map<String, Object> egress) {
            this(principal, krb5Conf, keytab, egress, List.of(), null, false, null);
        }

        public Resolved(String principal, String krb5Conf, String keytab, Map<String, Object> egress,
                        List<String> namenodes, String namenodePrincipal) {
            this(principal, krb5Conf, keytab, egress, namenodes, namenodePrincipal, false, null);
        }

        public Resolved(String principal, String krb5Conf, String keytab, Map<String, Object> egress,
                        List<String> namenodes, String namenodePrincipal, boolean password) {
            this(principal, krb5Conf, keytab, egress, namenodes, namenodePrincipal, password, null);
        }

        /** The key of the run's Secret: {@value #PASSWORD_KEY} for a {@code password} identity, otherwise {@value #KEYTAB_KEY}. */
        public String secretKey() {
            return this.password ? PASSWORD_KEY : KEYTAB_KEY;
        }

        /**
         * ADR 0114, lot K3: the key stays in a Secret of the infrastructure's namespace ({@link #clusterSecret});
         * nothing goes to the run's Secret ({@link #keytab} is null) and the run can go to an UNTRUSTED infrastructure.
         */
        public boolean inCluster() {
            return this.clusterSecret != null;
        }

        /** Lot K3b: Hadoop delegation tokens — neither {@code kinit}, nor sidecar, nor {@code krb5.conf}. */
        public boolean delegationTokens() {
            return this.clusterSecret != null && this.clusterSecret.delegationTokens();
        }

        /** The same, the key being a PASSWORD (lot K2). */
        Resolved asPassword() {
            return new Resolved(this.principal, this.krb5Conf, this.keytab, this.egress, this.namenodes, this.namenodePrincipal, true, this.clusterSecret);
        }

        /** The same, with the egress rule towards the managed KDC (realm of a service principal, lot K2). */
        Resolved withEgress(Map<String, Object> rule) {
            return rule == null ? this : new Resolved(this.principal, this.krb5Conf, this.keytab, rule, this.namenodes, this.namenodePrincipal,
                    this.password, this.clusterSecret);
        }

        /** The same, the key being the Secret {@code secret} of the infrastructure's namespace (lot K3): none in the run's Secret. */
        Resolved inCluster(ClusterSecret secret) {
            return new Resolved(this.principal, this.krb5Conf, null, this.egress, this.namenodes, this.namenodePrincipal, false, secret);
        }

        public Resolved {
            namenodes = namenodes == null ? List.of() : List.copyOf(namenodes);
        }

        @Override
        public String toString() {
            return "Resolved[principal=" + this.principal + (this.clusterSecret == null ? "" : ", " + this.clusterSecret) + "]";
        }

        /** The same, with the HDFS side of the cited Kerberized connections. */
        Resolved withHdfs(List<DataConnection> kerberized) {
            String nn = HiveMetastoreConnections.uniqueNamenodePrincipal(kerberized);
            // Rendered into a script (sed, XML): a principal outside this set is not set, and the log says so.
            if (nn != null && !SERVICE_PRINCIPAL.matcher(nn).matches()) {
                LOG.warn("run krb5: unreadable namenode principal, dfs.namenode.kerberos.principal not set");
                nn = null;
            }
            return new Resolved(this.principal, this.krb5Conf, this.keytab, this.egress, KerberosConnections.namenodes(kerberized), nn,
                    this.password, this.clusterSecret);
        }

        Map<String, Object> model() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("principal", this.principal);
            if (this.krb5Conf != null) {
                m.put("krb5Conf", this.krb5Conf);
            }
            // Lot K2: `kinit` reads GRAAL_KRB5_PASSWORD (secretKeyRef) instead of GRAAL_KRB5_KEYTAB (_kerberos.ftl).
            if (this.password) {
                m.put("password", true);
            }
            // Lot K3: the Secret of the customer's cluster, mounted by the kubelet into a platform container only
            // (kinit for a keytab, hadoop-tokens for tokens); never a secretKeyRef of the run's Secret.
            if (this.clusterSecret != null) {
                m.put("clusterSecret", Map.of("name", this.clusterSecret.name(), "key", this.clusterSecret.key()));
                if (this.clusterSecret.delegationTokens()) {
                    m.put("delegationTokens", true);
                }
            }
            m.put("namenodes", this.namenodes);
            if (this.namenodePrincipal != null) {
                m.put("namenodePrincipal", this.namenodePrincipal);
            }
            return m;
        }
    }

    /**
     * ADR 0114, lot K3: the Secret of a {@code cluster-secret} identity, in the namespace of the run's
     * infrastructure. Its NAME and KEY only: graal never reads it (neither vault nor Kubernetes API); the kubelet
     * mounts it.
     */
    public record ClusterSecret(String name, String key, boolean delegationTokens) {
    }

    /**
     * The RPC namenodes of the cited Kerberized {@code hdfs} connections, {@code hdfs://host:port} (declared RPC
     * port, otherwise 8020), hosts checked ({@link Krb5Conf#HOST}), without duplicates.
     */
    static List<String> namenodes(List<DataConnection> kerberized) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (DataConnection c : kerberized == null ? List.<DataConnection>of() : kerberized) {
            if (!DataConnection.HDFS.equals(c.getType()) || !c.kerberos() || StringUtils.isBlank(c.getHost())) {
                continue;
            }
            String host = hostOnly(c.getHost());
            int port = c.getRpcPort() == null ? 8020 : c.getRpcPort();
            if (host != null && Krb5Conf.HOST.matcher(host).matches() && port > 0 && port < 65536) {
                out.add("hdfs://" + host + ":" + port);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Lot K1, second part (2026-11-23): an engine that could not read a Kerberized HDFS with the pod's ticket is
     * refused with an explicit 400 ({@code RUN_CONNECTION_INVALID}) rather than going out with simple
     * authentication:
     * <ul>
     *   <li>Beam PYTHON: its HDFS file system goes through WebHDFS without SPNEGO ({@code hdfs} package);</li>
     *   <li>a JVM type launched with {@code java -jar} (without {@code main_class_name}): {@code -jar} ignores
     *   the classpath, where the run puts its Kerberized Hadoop configuration (a {@code -Xbootclasspath/a} would
     *   mask the jar's).</li>
     * </ul>
     * Only applies to a cited Kerberized {@code hdfs} connection: a ticket for Kafka or the metastore changes
     * nothing.
     */
    static void requireHadoopClient(Job job, List<DataConnection> kerberized) {
        if (job == null || job.getOptions() == null || namenodes(kerberized).isEmpty()) {
            return;
        }
        if (job.getOptions() instanceof graal.systems.system.BeamOptions beam && beam.usesPython()) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "Kerberos: a Beam Python pipeline cannot read a Kerberized HDFS (its HDFS file system is WebHDFS without SPNEGO); "
                            + "use Beam Java, Spark or Flink for this connection");
        }
        if (job.getOptions() instanceof graal.systems.system.JvmOptions jvm
                && !(jvm instanceof graal.systems.system.ApacheHadoopOptions) && !(jvm instanceof graal.systems.system.MapReduceOptions)
                && StringUtils.isBlank(jvm.getMainClassName())) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "Kerberos: a JVM job that reads a Kerberized HDFS needs main_class_name (java -jar ignores the classpath, "
                            + "where the run puts its Kerberized Hadoop configuration)");
        }
    }

    /** Empty if the job cites no Kerberized connection. */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run) {
        return resolve(tenant, job, run, Optional.empty());
    }

    /**
     * The same; for the run of a connection TEST (ADR 0114, lot K4, {@code ConnectionTestRuns.Launch}), the vault
     * keytab is the one graal-api has just opened UNDER THE CALLER'S PERMISSION (binding to the project and
     * destination, keytab label: {@code DataConnectionManager#openSecret}) — the test job has no identity, so
     * there is no identity to hand it to. The rest is the path of an ordinary run (krb5.conf, managed KDC,
     * refusals). The launch only cites the tested connection ({@code ConnectionTestRuns#canonicalJob}): any other
     * form is refused.
     */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run, Optional<graal.systems.system.ConnectionTestRuns.Launch> test) {
        return resolve(tenant, job, run, test, null);
    }

    /**
     * The same, with the TARGET of the run ({@code target}: the infrastructure or device that the launch read;
     * {@code null} = unknown, re-read by its identifier if a {@code cluster-secret} identity requires it).
     * ADR 0114, lot K3 (amends ADR 0088 §4): to an UNTRUSTED infrastructure, only a key that STAYS in the
     * customer's cluster ({@code cluster-secret}) goes through; a keytab that LEAVES graal (vault, password,
     * managed KDC) is refused ({@code INFRASTRUCTURE_NOT_TRUSTED}) BEFORE any secret read.
     */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run, Optional<graal.systems.system.ConnectionTestRuns.Launch> test,
                                            graal.systems.system.WithTargetAndMetadata target) {
        List<String> ids = job.getOptions() == null ? null : job.getOptions().getConnections();
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (ids == null || ids.isEmpty() || port == null) {
            return Mono.just(Optional.empty());
        }
        boolean onDevice = run != null && StringUtils.isNotBlank(run.getDeviceId());
        return port.internalFindConnections(tenant, job.getProjectId())
                .filter(c -> ids.contains(c.getId()) && (c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity()))
                .collectList()
                .flatMap(kerberized -> {
                    if (kerberized.isEmpty()) {
                        return Mono.just(Optional.<Resolved>empty());
                    }
                    // Lot K2 (PR 3): a designated identity that the read did not project — never a run without a ticket.
                    if (kerberized.stream().anyMatch(k -> k.designatesKerberosIdentity() && k.getKerberosProjection() == null && !k.managedKerberos())) {
                        return Mono.error(StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                                "connections: a cited connection designates a Kerberos identity that a run cannot use (kerberos_identity_id)"));
                    }
                    // Lot KG1: a kerberos_managed connection that the read could not identify (no managed KDC).
                    if (kerberized.stream().anyMatch(k -> k.managedKerberos() && !k.kerberos())) {
                        return Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException());
                    }
                    if (job.isContinuous()) {
                        // Review H1 (#5): a continuous job (Deployment) has no kinit init container; the keytab
                        // would stay in etcd for the whole life of the Deployment without anyone reading it.
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections: a Kerberos connection only serves a one-off job, not a continuous job"));
                    }
                    if (onDevice || target instanceof graal.systems.system.Device) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections: a Kerberos keytab is never handed to the cluster of a device"));
                    }
                    // Lot K3 (amends ADR 0088 §4): to an UNTRUSTED cluster, only a key that STAYS there goes through.
                    if (target instanceof graal.systems.system.Infrastructure infrastructure && !infrastructure.isTrusted()
                            && kerberized.stream().anyMatch(graal.systems.system.UntrustedClusters::keytabLeavesGraal)) {
                        return Mono.error(graal.systems.system.UntrustedClusters.refusal(infrastructure,
                                List.of("the Kerberos keytab of a data connection")).orElseThrow());
                    }
                    try {
                        // Lot K2 (PR 3): one EXPLICIT identity per run; never mixed with an implicit identity.
                        graal.systems.system.RunConnections.requireOneKerberosIdentity(kerberized);
                    } catch (RuntimeException e) {
                        return Mono.error(e);
                    }
                    // Review H1 (#6): all the cited Kerberized connections share principal, keytab AND KDCs;
                    // otherwise a connection would add its KDCs to the krb5.conf of a keytab it did not supply.
                    // (keytab absent for the managed KDC: its identity is the principal run/<project> and the KDC, lot KG1)
                    if (kerberized.stream().map(KerberosConnections::identityKey).distinct().count() > 1) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections: a run carries a single Kerberos identity (same principal, same keytab, same KDCs), these connections cite several "
                                        + kerberized.stream().map(DataConnection::getId).toList()));
                    }
                    // Lot K1, second part: an engine without a usable Kerberized Hadoop client is refused BEFORE any
                    // effect (the principal run/<project> of a managed KDC is not created yet).
                    try {
                        requireHadoopClient(job, kerberized);
                    } catch (RuntimeException e) {
                        return Mono.error(e);
                    }
                    DataConnection c = kerberized.getFirst();
                    graal.systems.system.KerberosProjection projection = c.getKerberosProjection();
                    boolean tested = test.isPresent() && test.get().connection() != null
                            && graal.systems.system.ConnectionTestRuns.kerberos(test.get().connection());
                    if (tested && (kerberized.size() != 1 || !c.getId().equals(test.get().connection().getId()))) {
                        return Mono.error(StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB));
                    }
                    if (projection != null && projection.clusterSecret()) {
                        // Lot K3: no key to open, not even for a test (nothing is read).
                        return inCluster(tenant, run, target, kerberized, c, projection);
                    }
                    if (c.managedKerberos()) {
                        return managed(tenant, job, kerberized).map(r -> r.map(k -> k.withHdfs(kerberized)));
                    }
                    String conf;
                    try {
                        conf = conf(c.kerberosRealm(), c.getKerberosKdcs(), projection == null ? null : projection.realm(), kerberized).render();
                    } catch (IllegalArgumentException e) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections: " + e.getMessage() + " (connection " + c.getId() + ")"));
                    }
                    Map<String, Object> managedService = managedServiceEgress(kerberized);
                    boolean password = projection != null && projection.password();
                    if (tested) {
                        String key = test.get().secret();
                        if (StringUtils.isBlank(key)) {
                            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException(
                                    "a Kerberos connection is tested with its keytab: secret_id is missing"));
                        }
                        Resolved r = new Resolved(c.getKerberosPrincipal(), conf, key).withEgress(managedService).withHdfs(kerberized);
                        return Mono.just(Optional.of(password ? r.asPassword() : r));
                    }
                    if (projection != null && projection.explicit()) {
                        // Lot K2 (PR 3): the IDENTITY's key, decided by the job's identity at launch (review of #941, no. 1).
                        graal.systems.system.KerberosIdentity identity = projection.identity();
                        return this.secrets.kerberosSecret(tenant, job, identity.getSecretId(), identity.getSource(), projection.realm().getName())
                                .flatMap(key -> observeKvno(tenant, identity, key).thenReturn(key))
                                .map(key -> {
                                    Resolved r = new Resolved(c.getKerberosPrincipal(), conf, key).withEgress(managedService).withHdfs(kerberized);
                                    return Optional.of(password ? r.asPassword() : r);
                                });
                    }
                    return this.secrets.boundSecretData(tenant, job, c.getSecretId(), c.destination())
                            .map(keytab -> Optional.of(new Resolved(c.getKerberosPrincipal(), conf, keytab).withEgress(managedService).withHdfs(kerberized)));
                });
    }

    /** ADR 0114, lot K3: the infrastructures (place of a {@code cluster-secret} identity); absent from hand-built tests. */
    private ObjectProvider<graal.systems.system.adapter.InfrastructureRepositoryAdapter> infrastructures;
    private graal.systems.k8s.NamespaceUtils namespaces;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setInfrastructures(ObjectProvider<graal.systems.system.adapter.InfrastructureRepositoryAdapter> infrastructures) {
        this.infrastructures = infrastructures;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaces(graal.systems.k8s.NamespaceUtils namespaces) {
        this.namespaces = namespaces;
    }

    /**
     * ADR 0114, lot K3: the ticket of a {@code cluster-secret} identity. Nothing is read: neither the vault nor
     * the Secret (no call to the Kubernetes API); the template has the kubelet mount the Secret into a PLATFORM
     * container.
     * <ul>
     *   <li>PLACE: the run goes to the identity's infrastructure, and it alone (400 {@code
     *   RUN_CONNECTION_INVALID}); the
     *       place rule ({@link graal.systems.system.KerberosClusterSecrets#placementProblem}) is REPLAYED: an
     *       infrastructure that has become shared, without a namespace of its own, or whose namespace has become
     *       another's, is refused;</li>
     *   <li>{@code keytab} content: {@code kinit} + {@code krb5-renew} like a vault keytab, krb5.conf and egress
     *       to the realm's KDCs; {@code delegation-token} content (K3b): {@code hdfs} only, neither {@code
     *       kinit}, nor sidecar, nor krb5.conf, no egress to a KDC; graal does not renew the tokens.</li>
     * </ul>
     */
    private Mono<Optional<Resolved>> inCluster(Tenant tenant, JobRun run, graal.systems.system.WithTargetAndMetadata target,
                                               List<DataConnection> kerberized, DataConnection c, graal.systems.system.KerberosProjection projection) {
        graal.systems.system.KerberosIdentity identity = projection.identity();
        String where = run == null ? null : run.getInfrastructureId();
        if (where == null || !where.equals(identity.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("connection " + c.getId()
                    + " designates the Kerberos identity " + identity.getId() + " (cluster-secret): its runs go to infrastructure "
                    + identity.getInfrastructureId() + " only, whose namespace holds its Secret"));
        }
        boolean tokens = projection.delegationTokens();
        if (tokens && kerberized.stream().anyMatch(k -> !DataConnection.HDFS.equals(k.getType()))) {
            return Mono.error(StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                    "connections: Hadoop delegation tokens (content delegation-token) serve hdfs connections only"));
        }
        ClusterSecret secret = new ClusterSecret(identity.getSecretName(), identity.getSecretKey(), tokens);
        return placement(tenant, where, target).then(Mono.fromCallable(() -> {
            if (tokens) {
                return Optional.of(new Resolved(c.getKerberosPrincipal(), realmOnly(c.kerberosRealm()), null).inCluster(secret)
                        .withHdfs(kerberized));
            }
            String conf = conf(c.kerberosRealm(), c.getKerberosKdcs(), projection.realm(), kerberized).render();
            return Optional.of(new Resolved(c.getKerberosPrincipal(), conf, null).withEgress(managedServiceEgress(kerberized))
                    .inCluster(secret).withHdfs(kerberized));
        }).onErrorMap(IllegalArgumentException.class, e -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                "connections: " + e.getMessage() + " (connection " + c.getId() + ")")));
    }

    /**
     * Lot K3b: the {@code krb5.conf} of a run with delegation tokens — {@code [libdefaults]} ONLY, the default realm
     * and no KDC (neither a {@code [realms]} section nor DNS). Hadoop's UGI in {@code kerberos} authentication
     * requires a default realm for its {@code auth_to_local} rule ("Can't get Kerberos realm … Cannot locate
     * default realm" at the first {@code hdfs dfs}, measured on the k3d bench on 2026-11-25); without a known KDC
     * or network egress to a KDC, no ticket can be requested: only the tokens are used.
     */
    static String realmOnly(String realm) {
        if (realm == null || !realm.matches("^[A-Z0-9][A-Z0-9.-]{0,252}$")) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("Hadoop delegation tokens: the realm of the principal is unreadable");
        }
        return "[libdefaults]\n  default_realm = " + realm + "\n  dns_lookup_kdc = false\n  dns_lookup_realm = false\n  rdns = false\n";
    }

    /** The place rule, replayed at launch on the infrastructure that was read (or re-read by its identifier). */
    private Mono<Void> placement(Tenant tenant, String infrastructureId, graal.systems.system.WithTargetAndMetadata target) {
        graal.systems.system.adapter.InfrastructureRepositoryAdapter repository = this.infrastructures == null ? null : this.infrastructures.getIfAvailable();
        Mono<Optional<graal.systems.system.Infrastructure>> read = target instanceof graal.systems.system.Infrastructure infrastructure
                && infrastructureId.equals(infrastructure.getId()) ? Mono.just(Optional.of(infrastructure))
                : repository == null ? Mono.just(Optional.empty())
                : repository.findInfrastructureById(tenant, infrastructureId).map(Optional::of).defaultIfEmpty(Optional.empty());
        return read.flatMap(found -> {
            graal.systems.system.Infrastructure infrastructure = found.orElse(null);
            String namespace = graal.systems.system.KerberosClusterSecrets.namespaceOf(infrastructure);
            Mono<graal.systems.system.KerberosClusterSecrets.NamespaceSharing> others = namespace == null || repository == null
                    ? Mono.just(graal.systems.system.KerberosClusterSecrets.NamespaceSharing.NONE)
                    : repository.namespaceSharing(infrastructure, namespace).defaultIfEmpty(graal.systems.system.KerberosClusterSecrets.NamespaceSharing.NONE);
            return others.flatMap(n -> {
                String problem = graal.systems.system.KerberosClusterSecrets.placementProblem(tenant, infrastructure, this.namespaces, n);
                return problem == null ? Mono.<Void>empty()
                        : Mono.error(StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("Kerberos identity (cluster-secret): " + problem));
            });
        });
    }

    /** What makes the identity of a cited Kerberized connection: the designated identity, otherwise the previous tuple. */
    private static Object identityKey(DataConnection k) {
        if (k.designatesKerberosIdentity()) {
            return List.of("identity", k.getKerberosIdentityId());
        }
        return java.util.Arrays.asList(k.getKerberosPrincipal(), k.getSecretId(), k.managedKerberos(),
                List.copyOf(new java.util.TreeSet<>(k.getKerberosKdcs() == null ? List.<String>of() : k.getKerberosKdcs())));
    }

    /**
     * Lot K2 (PR 3): the egress rule to the MANAGED KDC when a cited SERVICE principal is in its realm (a run under
     * an AD keytab towards a service of the managed realm, through the KG3 trust); {@code null} otherwise.
     */
    static Map<String, Object> managedServiceEgress(List<DataConnection> kerberized) {
        for (DataConnection k : kerberized) {
            graal.systems.system.KerberosProjection p = k.getKerberosProjection();
            if (p == null) {
                continue;
            }
            for (graal.systems.system.KerberosRealm realm : p.serviceRealms()) {
                if (realm.isManaged() && realm.getKdcs() != null && !realm.getKdcs().isEmpty()) {
                    return managedEgress(realm.getKdcs().getFirst());
                }
            }
        }
        return null;
    }

    /** The Kerberos identities (writing the observed kvno); absent from tests that build this component by hand. */
    private ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> identities;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIdentities(ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> identities) {
        this.identities = identities;
    }

    /**
     * Lot K2 (PR 3): the kvno and encryption types OBSERVED in the keytab of a {@code keytab} identity, written
     * SEPARATELY when they have changed (rotation in AD: the console shows it). A failure (unreadable keytab, no
     * database) is ignored — the run starts, {@code kinit} will name a wrong keytab — and never logged with the
     * keytab; the decoded bytes are erased.
     */
    Mono<Void> observeKvno(Tenant tenant, graal.systems.system.KerberosIdentity identity, String keytab) {
        graal.systems.system.adapter.KerberosIdentityRepositoryAdapter repository = this.identities == null ? null : this.identities.getIfAvailable();
        if (repository == null || !graal.systems.system.KerberosIdentity.KEYTAB.equals(identity.getSource())) {
            return Mono.empty();
        }
        Optional<graal.systems.system.KeytabFile.Observed> seen = observe(keytab, identity.getPrincipal());
        if (seen.isEmpty() || java.util.Objects.equals(seen.get().kvno(), identity.getKvno())
                && java.util.Objects.equals(seen.get().enctypes(), identity.getEnctypesObserved())) {
            return Mono.empty();
        }
        return repository.recordObservation(tenant.getId(), identity.getId(), seen.get().kvno(), seen.get().enctypes(), java.time.Instant.now())
                .onErrorResume(e -> {
                    LOG.debug("observed kvno of identity {} not written ({})", identity.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
    }

    /** What the keytab (base64) says about the principal; empty if it is unreadable. Decoded bytes erased. */
    static Optional<graal.systems.system.KeytabFile.Observed> observe(String keytab, String principal) {
        byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(keytab.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        try {
            return graal.systems.system.KeytabFile.parse(bytes).observe(principal);
        } catch (RuntimeException e) {
            return Optional.empty();
        } finally {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    /**
     * Lot KG1: the {@code run/<project>} identity of the tenant's MANAGED KDC — created if needed, KDC patched
     * and awaited ({@code ManagedKdcManagerInputPort#runIdentity}), keytab written by graal-api ({@code
     * KdcKeys}); then the same path as a supplied keytab (run Secret, {@code kinit} init container, in-memory
     * ticket). The run's egress targets the KDC pods on {@value #MANAGED_KDC_POD_PORT} ({@link Resolved#egress}).
     */
    private Mono<Optional<Resolved>> managed(Tenant tenant, Job job, List<DataConnection> kerberized) {
        graal.systems.system.port.ManagedKdcManagerInputPort port = this.managedKdcs == null ? null : this.managedKdcs.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("kerberos.kdc"));
        }
        graal.systems.system.KerberosProjection projection = kerberized.getFirst().getKerberosProjection();
        graal.systems.system.KerberosRealm realm = projection == null ? null : projection.realm();
        return port.runIdentity(tenant, job.getProjectId())
                .map(identity -> Optional.of(new Resolved(identity.principal(),
                        conf(identity.realm(), List.of(identity.kdc()), realm, kerberized).render(), identity.keytab(), managedEgress(identity.kdc()))));
    }

    /** {@code namespace}, {@code ports} and {@code podLabels} of the egress rule to the managed KDC pods. */
    static Map<String, Object> managedEgress(String kdc) {
        String host = kdc.contains(":") ? kdc.substring(0, kdc.lastIndexOf(':')) : kdc;
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("namespace", graal.systems.system.RunConnections.namespaceOf(host));
        rule.put("ports", List.of(MANAGED_KDC_POD_PORT));
        rule.put("podLabels", Map.of("app", host.substring(0, host.indexOf('.'))));
        return rule;
    }

    /** The run's {@code krb5.conf}: the identity's realm and KDCs, the connections' {@code [domain_realm]}, requested lifetime. */
    Krb5Conf conf(String realm, List<String> kdcs, List<DataConnection> kerberized) {
        return conf(realm, kdcs, null, kerberized);
    }

    /**
     * Lot K2 (PR 3): the run's MULTI-REALM {@code krb5.conf}.
     * <ul>
     *   <li>{@code [realms]}: the identity's realm (its KDCs), then those of the cited service principals,
     *   resolved by
     *       (tenant, name) among the declared realms and that of the managed KDC ({@code
     *       KerberosProjection#serviceRealms});</li>
     *   <li>encryption types, {@code ticket_lifetime} and {@code renew_lifetime}: those of the identity's realm
     *       ({@code identityRealm}), the bench setting {@code graal.kerberos.run.ticket-lifetime} taking
     *       precedence;</li>
     *   <li>{@code [domain_realm]}: the declared hosts of connections whose service is in a rendered realm, then
     *   the hosts and
     *       suffixes ({@code .acme.fr}) declared by the rendered realms — an exact host of a connection wins;</li>
     *   <li>{@code [capaths]}: those of the identity's realm.</li>
     * </ul>
     *
     * @param identityRealm the realm of the EXPLICIT identity (declared or projection of the managed KDC); {@code
     * null} for a
     *                      connection from before (AES by default, KDC's lifetime)
     */
    Krb5Conf conf(String realm, List<String> kdcs, graal.systems.system.KerberosRealm identityRealm, List<DataConnection> kerberized) {
        Map<String, graal.systems.system.KerberosRealm> services = new LinkedHashMap<>();
        for (DataConnection k : kerberized == null ? List.<DataConnection>of() : kerberized) {
            if (k.getKerberosProjection() != null) {
                k.getKerberosProjection().serviceRealmsByName().forEach((name, r) -> {
                    if (!name.equals(realm) && r.getKdcs() != null && !r.getKdcs().isEmpty()) {
                        services.putIfAbsent(name, r);
                    }
                });
            }
        }
        Map<String, List<String>> more = new LinkedHashMap<>();
        services.forEach((name, r) -> more.put(name, r.getKdcs()));
        java.util.Set<String> rendered = new java.util.LinkedHashSet<>();
        rendered.add(realm);
        rendered.addAll(services.keySet());
        Map<String, String> mapping = domainRealm(rendered, realm, kerberized);
        List<graal.systems.system.KerberosRealm> declaring = new java.util.ArrayList<>();
        if (identityRealm != null) {
            declaring.add(identityRealm);
        }
        declaring.addAll(services.values());
        for (graal.systems.system.KerberosRealm r : declaring) {
            for (String entry : r.getDomainRealm() == null ? List.<String>of() : r.getDomainRealm()) {
                mapping.putIfAbsent(entry.strip().toLowerCase(java.util.Locale.ROOT), r.getName());
            }
        }
        java.time.Duration lifetime = this.ticketLifetime;
        if (lifetime == null && identityRealm != null && identityRealm.getTicketLifetime() != null) {
            lifetime = java.time.Duration.ofSeconds(identityRealm.getTicketLifetime());
        }
        Krb5Conf conf = Krb5Conf.of(realm, kdcs).withRealms(more).withDomainRealm(mapping).withTicketLifetime(lifetime);
        if (identityRealm != null) {
            conf = conf.withEnctypes(identityRealm.effectiveEnctypes(),
                    identityRealm.getRenewLifetime() == null ? null : java.time.Duration.ofSeconds(identityRealm.getRenewLifetime()));
            if (identityRealm.getCapaths() != null && !identityRealm.getCapaths().isEmpty()) {
                conf = conf.withCapaths(Map.of(realm, new LinkedHashMap<>(identityRealm.getCapaths())));
            }
        }
        return conf;
    }

    /**
     * {@code [domain_realm]}: each DECLARED host (host, datanodes) of a cited Kerberized connection → the realm
     * of its service principal, when it is the run's realm (the only one whose KDCs the {@code krb5.conf}
     * carries). A service principal of another realm (inter-realm) cannot be determined here — neither that
     * realm's KDC nor the path: nothing is set for its hosts, and the log says so. Exact hosts only, never a
     * guessed domain suffix.
     */
    static Map<String, String> domainRealm(String realm, List<DataConnection> kerberized) {
        return domainRealm(java.util.Set.of(realm), realm, kerberized);
    }

    /** The same for a multi-realm {@code krb5.conf} (lot K2): a service of ANY rendered realm. */
    static Map<String, String> domainRealm(java.util.Set<String> rendered, String realm, List<DataConnection> kerberized) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (DataConnection c : kerberized == null ? List.<DataConnection>of() : kerberized) {
            String service = c.effectiveServicePrincipal();
            int at = service == null ? -1 : service.lastIndexOf('@');
            String serviceRealm = at < 0 ? realm : service.substring(at + 1);
            List<String> hosts = new java.util.ArrayList<>();
            if (StringUtils.isNotBlank(c.getHost())) {
                hosts.add(c.getHost());
            }
            if (c.getDatanodes() != null) {
                hosts.addAll(c.getDatanodes());
            }
            if (!rendered.contains(serviceRealm)) {
                if (!hosts.isEmpty()) {
                    LOG.info("run krb5.conf: connection {} has a service principal of realm {} (run: {}), a realm neither declared nor managed"
                                    + " — no [domain_realm] for its hosts", c.getId(), serviceRealm, realm);
                }
                continue;
            }
            for (String h : hosts) {
                String host = hostOnly(h);
                if (host != null && Krb5Conf.HOST.matcher(host).matches()) {
                    mapping.putIfAbsent(host, serviceRealm);
                }
            }
        }
        return mapping;
    }

    /** The host of a {@code host} or {@code host:port} entry, in lowercase; {@code null} for an IPv6 address. */
    private static String hostOnly(String value) {
        String v = value.strip().toLowerCase(java.util.Locale.ROOT);
        if (v.startsWith("[") || v.chars().filter(ch -> ch == ':').count() > 1) {
            return null;
        }
        int colon = v.indexOf(':');
        return colon < 0 ? v : v.substring(0, colon);
    }

    /**
     * ADR 0114, lot K4: the runtime image (logical name in the ConfigMap, {@code graal.runtime.images.<name>})
     * that carries the client for the action of a Kerberized test — {@code hdfs} ({@code hdfs} command), Spark's
     * Hive client, the Kafka tools. Empty: 501 {@code runtime-image/<name>} through {@link
     * RuntimeImageResolver#require}.
     */
    static String probeImage(String type) {
        return switch (type == null ? "" : type) {
            case DataConnection.HDFS -> RuntimeImageResolver.HADOOP;
            case DataConnection.HIVE_METASTORE -> RuntimeImageResolver.SPARK;
            case DataConnection.KAFKA -> RuntimeImageResolver.KAFKA;
            default -> throw StandardErrorCodes.JOB_INVALID.wrapAsException(graal.systems.system.ConnectionTestRuns.NOT_A_PUBLIC_JOB);
        };
    }

    /**
     * The {@code kinit} attempts of a TEST run (lot K4): 4 instead of 10. A new pod is admitted by the network
     * policy only after a few seconds (first attempt always refused on k3s, measured); beyond that, the caller waits
     * for their answer ({@code test-in-run.kerberos-timeout}) and an unreachable KDC must be named before.
     */
    static final int TEST_KINIT_TRIES = 4;

    /** The feature switched off (501) of a cluster too old for the native {@code krb5-renew} sidecar. */
    static final String NATIVE_SIDECAR_FEATURE = "kerberos.native-sidecar";

    /**
     * The NATIVE sidecar ({@code restartPolicy: Always} of an init container) requires Kubernetes 1.29 or more
     * (beta enabled by default; GA in 1.33). Older, the apiserver REMOVES the field: {@code krb5-renew} becomes
     * an ordinary init container that never finishes, and the pod stays in {@code Init} until its deadline,
     * keytab present (security review of 2026-11-22, no. 5). A tenant cluster that is too old is therefore
     * refused with an explicit 501; an unreadable version is let through (dev and prod are on 1.31), and the log
     * says so. Blocking call: on the scheduler's thread, never an event loop.
     */
    static void requireNativeSidecar(io.fabric8.kubernetes.client.KubernetesClient client) {
        io.fabric8.kubernetes.client.VersionInfo version;
        try {
            version = client.getKubernetesVersion();
        } catch (RuntimeException e) {
            LOG.warn("Unreadable cluster version ({}): the native Kerberos sidecar is assumed available", e.getMessage());
            return;
        }
        if (version != null && !supportsNativeSidecar(version.getMajor(), version.getMinor())) {
            LOG.warn("Cluster on Kubernetes {}.{}: no native sidecar (≥ 1.29), Kerberos run refused", version.getMajor(), version.getMinor());
            throw new graal.systems.core.FeatureDisabledException(NATIVE_SIDECAR_FEATURE);
        }
    }

    /** {@code major.minor} ≥ 1.29; an unreadable version ({@code "1"}, {@code "31+"} are readable): true. */
    static boolean supportsNativeSidecar(String major, String minor) {
        int ma = leadingNumber(major);
        int mi = leadingNumber(minor);
        if (ma < 0 || mi < 0) {
            return true;
        }
        return ma > 1 || ma == 1 && mi >= 29;
    }

    private static int leadingNumber(String value) {
        if (value == null) {
            return -1;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d{1,4})").matcher(value.strip());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** One realm and its KDCs, AES only, TCP only, without DNS ({@link Krb5Conf}): hive catalogs of dedicated engines, tests. */
    static String krb5Conf(String realm, List<String> kdcs) {
        return Krb5Conf.of(realm, kdcs).render();
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KerberosConnections.class);
}
