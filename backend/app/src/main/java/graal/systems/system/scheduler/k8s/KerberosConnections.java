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
 * Une connexion kerbérisée ({@code hdfs}, {@code hive-metastore}, {@code kafka}) citée par un job
 * ({@code options.connections}, ADR 0105 lot H1, ADR 0114 lot K1) : le run reçoit un ticket Kerberos, jamais la keytab.
 *
 * <p>La keytab (le secret de la connexion, ou celle que graal-api calcule pour le KDC géré) est remise au Secret du run
 * sous la clé {@value #KEYTAB_KEY} (keytab du coffre : aux règles des secrets low-code,
 * {@link LowCodeSecrets#boundSecretData} — l'IDENTITÉ du job a {@code /secret/read}, le secret porte
 * {@code graal.systems/project} = le projet et {@code lowcode-host} = la destination de la connexion). Seul
 * l'init-container {@code kinit} de la plateforme la lit ({@code secretKeyRef}) et la pose dans un volume EN MÉMOIRE
 * que seuls lui et le sidecar natif {@code krb5-renew} montent ; le sidecar renouvelle le ticket depuis elle avant son
 * expiration, pendant tout le run (K1). Le conteneur principal ne monte que le cache et le {@code krb5.conf}, en
 * LECTURE SEULE ({@code KRB5CCNAME}, {@code KRB5_CONFIG}) : gabarits {@code _kerberos.ftl} et
 * {@code kerberos-ticket.sh}.</p>
 *
 * <p>Le {@code krb5.conf} est rendu ici, d'un modèle structuré ({@link Krb5Conf}) : AES seul, TCP seul, sans DNS, et
 * {@code [domain_realm]} des hôtes déclarés des connexions citées dont le principal de service est du realm du run.</p>
 *
 * <p>Un run porte UNE identité Kerberos : deux connexions kerbérisées de principaux différents sont refusées (400).
 * Jamais vers le cluster d'un device (400), ni — pour une clé qui PART de graal (keytab du coffre, mot de passe, KDC géré)
 * — vers une infrastructure non fiable ({@code INFRASTRUCTURE_NOT_TRUSTED}, avant toute lecture). ADR 0114, lot K3 (amende
 * l'ADR 0088 §4) : une identité {@code cluster-secret} désigne un Secret du namespace de l'infrastructure du run, que graal
 * ne lit jamais ; elle passe, fiable ou non, sur cette infrastructure seule ({@link #inCluster}).</p>
 */
@lombok.extern.slf4j.Slf4j
@Component
public class KerberosConnections {

    /** La clé du Secret du run qui porte la keytab (base64), lue par l'init-container {@code kinit} seulement. */
    static final String KEYTAB_KEY = "GRAAL_KRB5_KEYTAB";
    /**
     * ADR 0114, lot K2 (PR 3) : la clé du Secret du run qui porte le MOT DE PASSE d'une identité {@code password} (base64
     * de la valeur du secret), lue par l'init-container {@code kinit} seulement ({@code secretKeyRef}) ; le script l'écrit
     * 0400 dans le volume en mémoire de la keytab et la donne à {@code kinit} sur son entrée.
     */
    static final String PASSWORD_KEY = "GRAAL_KRB5_PASSWORD";
    /** Le modèle des gabarits ({@code job.yaml.ftl}) : {@code principal}, {@code krb5Conf}. */
    static final String MODEL = "kerberos";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final LowCodeSecrets secrets;

    public KerberosConnections(ObjectProvider<DataConnectionManagerInputPort> connections, LowCodeSecrets secrets) {
        this.connections = connections;
        this.secrets = secrets;
    }

    /** Le KDC GÉRÉ du locataire (lot KG1) ; absent des tests qui construisent ce composant à la main. */
    private ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedKdcs(ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs) {
        this.managedKdcs = managedKdcs;
    }

    /** {@code graal.kerberos.run.ticket-lifetime} : la durée DEMANDÉE du ticket ; {@code null} : celle du KDC. */
    private java.time.Duration ticketLifetime;

    @org.springframework.beans.factory.annotation.Value("${graal.kerberos.run.ticket-lifetime:}")
    void setTicketLifetime(String lifetime) {
        this.ticketLifetime = StringUtils.isBlank(lifetime) ? null : java.time.Duration.parse(lifetime.strip());
        if (this.ticketLifetime != null && this.ticketLifetime.toSeconds() < 60) {
            throw new IllegalStateException("graal.kerberos.run.ticket-lifetime : 60 s au moins (" + lifetime + ")");
        }
        if (this.ticketLifetime != null && this.ticketLifetime.toSeconds() < 300) {
            // Mesuré le 2026-11-24 (ADR 0114) : Samba AD 4.20.6 refuse tout ticket de service demandé avec un TGT à 120 s ou
            // moins de sa fin ; le sidecar renouvelle au plus tard 240 s avant l'échéance (kerberos-ticket.sh).
            log.warn("graal.kerberos.run.ticket-lifetime = {} : sous 5 min, un run qui parle à un Active Directory voit ses "
                    + "tickets de service refusés (« Ticket expired » à 2 min ou moins de la fin du TGT) — réglage de banc seulement", lifetime);
        }
    }

    /** Un principal de service tel que le rendent les gabarits ({@code nn/_HOST@REALM}, {@code nn/hôte@REALM}). */
    static final java.util.regex.Pattern SERVICE_PRINCIPAL = java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}(/[A-Za-z0-9._-]{1,253})?@[A-Z0-9.-]{1,253}$");

    /** Le port du conteneur du KDC géré : celui que la NetworkPolicy du run doit ouvrir (après la traduction du Service). */
    static final int MANAGED_KDC_POD_PORT = 8888;

    /**
     * Ce que le run reçoit : la keytab pour le Secret du run, le principal et le {@code krb5.conf} pour le gabarit — et,
     * quand il cite une connexion {@code hdfs} kerbérisée (lot K1, seconde partie, 2026-11-23), ses namenodes
     * ({@code hdfs://hôte:port} : les jetons de délégation des workers de Spark réparti) et le principal du namenode s'il
     * est unique ({@code dfs.namenode.kerberos.principal} du {@code core-site.xml} de chaque moteur,
     * {@code kerberos.hadoop.sh.ftl}).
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

        /** La clé du Secret du run : {@value #PASSWORD_KEY} pour une identité {@code password}, sinon {@value #KEYTAB_KEY}. */
        public String secretKey() {
            return this.password ? PASSWORD_KEY : KEYTAB_KEY;
        }

        /**
         * ADR 0114, lot K3 : la clé reste dans un Secret du namespace de l'infrastructure ({@link #clusterSecret}) ; rien
         * ne part au Secret du run ({@link #keytab} est nulle) et le run peut partir sur une infrastructure NON fiable.
         */
        public boolean inCluster() {
            return this.clusterSecret != null;
        }

        /** Lot K3b : des jetons de délégation Hadoop — ni {@code kinit}, ni sidecar, ni {@code krb5.conf}. */
        public boolean delegationTokens() {
            return this.clusterSecret != null && this.clusterSecret.delegationTokens();
        }

        /** Le même, la clé étant un MOT DE PASSE (lot K2). */
        Resolved asPassword() {
            return new Resolved(this.principal, this.krb5Conf, this.keytab, this.egress, this.namenodes, this.namenodePrincipal, true, this.clusterSecret);
        }

        /** Le même, avec la règle de sortie vers le KDC géré (realm d'un principal de service, lot K2). */
        Resolved withEgress(Map<String, Object> rule) {
            return rule == null ? this : new Resolved(this.principal, this.krb5Conf, this.keytab, rule, this.namenodes, this.namenodePrincipal,
                    this.password, this.clusterSecret);
        }

        /** Le même, la clé étant le Secret {@code secret} du namespace de l'infrastructure (lot K3) : aucune au Secret du run. */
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

        /** Le même, avec le côté HDFS des connexions kerbérisées citées. */
        Resolved withHdfs(List<DataConnection> kerberized) {
            String nn = HiveMetastoreConnections.uniqueNamenodePrincipal(kerberized);
            // Rendu dans un script (sed, XML) : un principal hors de ce jeu n'est pas posé, et le journal le dit.
            if (nn != null && !SERVICE_PRINCIPAL.matcher(nn).matches()) {
                LOG.warn("krb5 du run : principal de namenode illisible, dfs.namenode.kerberos.principal non posé");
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
            // Lot K2 : `kinit` lit GRAAL_KRB5_PASSWORD (secretKeyRef) au lieu de GRAAL_KRB5_KEYTAB (_kerberos.ftl).
            if (this.password) {
                m.put("password", true);
            }
            // Lot K3 : le Secret du cluster du client, monté par le kubelet dans un conteneur de la plateforme seulement
            // (kinit pour une keytab, hadoop-tokens pour des jetons) ; jamais une secretKeyRef du Secret du run.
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
     * ADR 0114, lot K3 : le Secret d'une identité {@code cluster-secret}, dans le namespace de l'infrastructure du run. Son
     * NOM et sa CLÉ seulement : graal ne le lit jamais (ni coffre, ni API Kubernetes) ; le kubelet le monte.
     */
    public record ClusterSecret(String name, String key, boolean delegationTokens) {
    }

    /**
     * Les namenodes RPC des connexions {@code hdfs} kerbérisées citées, {@code hdfs://hôte:port} (port RPC déclaré, sinon
     * 8020), hôtes contrôlés ({@link Krb5Conf#HOST}), sans doublon.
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
     * Lot K1, seconde partie (2026-11-23) : un moteur qui ne saurait pas lire un HDFS kerbérisé avec le ticket du pod est
     * refusé en 400 nommé ({@code RUN_CONNECTION_INVALID}) plutôt que de partir en authentification simple :
     * <ul>
     *   <li>Beam PYTHON : son système de fichiers HDFS passe par WebHDFS sans SPNEGO (paquet {@code hdfs}) ;</li>
     *   <li>un type JVM lancé en {@code java -jar} (sans {@code main_class_name}) : {@code -jar} ignore le classpath, où le
     *   run pose sa configuration Hadoop kerbérisée (un {@code -Xbootclasspath/a} masquerait celle du jar).</li>
     * </ul>
     * Ne vaut que pour une connexion {@code hdfs} kerbérisée citée : un ticket pour Kafka ou le métastore ne change rien.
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

    /** Vide si le job ne cite aucune connexion kerbérisée. */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run) {
        return resolve(tenant, job, run, Optional.empty());
    }

    /**
     * Le même ; pour le run d'un TEST de connexion (ADR 0114, lot K4, {@code ConnectionTestRuns.Launch}), la keytab du
     * coffre est celle que graal-api vient d'ouvrir SOUS LE DROIT DE L'APPELANT (liaison au projet et à la destination,
     * label de keytab : {@code DataConnectionManager#openSecret}) — le job du test n'a pas d'identité, il n'y a donc
     * pas d'identité à qui la remettre. Le reste est le chemin d'un run ordinaire (krb5.conf, KDC géré, refus). Le
     * lancement ne cite que la connexion testée ({@code ConnectionTestRuns#canonicalJob}) : toute autre forme est refusée.
     */
    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run, Optional<graal.systems.system.ConnectionTestRuns.Launch> test) {
        return resolve(tenant, job, run, test, null);
    }

    /**
     * Le même, avec la CIBLE du run ({@code target} : l'infrastructure ou le device que le lancement a lus ; {@code null}
     * = inconnue, relue par son identifiant si une identité {@code cluster-secret} l'exige). ADR 0114, lot K3 (amende
     * l'ADR 0088 §4) : vers une infrastructure NON fiable, seule une clé qui RESTE dans le cluster du client
     * ({@code cluster-secret}) passe ; une keytab qui PART de graal (coffre, mot de passe, KDC géré) est refusée
     * ({@code INFRASTRUCTURE_NOT_TRUSTED}) AVANT toute lecture de secret.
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
                    // Lot K2 (PR 3) : une identité désignée que la lecture n'a pas projetée — jamais un run sans ticket.
                    if (kerberized.stream().anyMatch(k -> k.designatesKerberosIdentity() && k.getKerberosProjection() == null && !k.managedKerberos())) {
                        return Mono.error(StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException(
                                "connections : a cited connection designates a Kerberos identity that a run cannot use (kerberos_identity_id)"));
                    }
                    // Lot KG1 : une connexion kerberos_managed que la lecture n'a pas pu identifier (pas de KDC géré).
                    if (kerberized.stream().anyMatch(k -> k.managedKerberos() && !k.kerberos())) {
                        return Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException());
                    }
                    if (job.isContinuous()) {
                        // Revue H1 (#5) : un job continu (Deployment) n'a pas d'init-container kinit ; la keytab
                        // resterait dans etcd toute la vie du Deployment sans que personne ne la lise.
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections : une connexion Kerberos ne sert qu'un job ponctuel, pas un job continu"));
                    }
                    if (onDevice || target instanceof graal.systems.system.Device) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections : une keytab Kerberos n'est jamais remise au cluster d'un device"));
                    }
                    // Lot K3 (amende l'ADR 0088 §4) : vers un cluster NON fiable, seule une clé qui y RESTE passe.
                    if (target instanceof graal.systems.system.Infrastructure infrastructure && !infrastructure.isTrusted()
                            && kerberized.stream().anyMatch(graal.systems.system.UntrustedClusters::keytabLeavesGraal)) {
                        return Mono.error(graal.systems.system.UntrustedClusters.refusal(infrastructure,
                                List.of("the Kerberos keytab of a data connection")).orElseThrow());
                    }
                    try {
                        // Lot K2 (PR 3) : une identité EXPLICITE par run ; jamais mêlée à une identité implicite.
                        graal.systems.system.RunConnections.requireOneKerberosIdentity(kerberized);
                    } catch (RuntimeException e) {
                        return Mono.error(e);
                    }
                    // Revue H1 (#6) : toutes les connexions kerbérisées citées partagent principal, keytab ET KDC ;
                    // sinon une connexion ajouterait ses KDC au krb5.conf d'une keytab qu'elle n'a pas fournie.
                    // (keytab absente pour le KDC géré : son identité est le principal run/<projet> et le KDC, lot KG1)
                    if (kerberized.stream().map(KerberosConnections::identityKey).distinct().count() > 1) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections : un run porte une seule identité Kerberos (même principal, même keytab, mêmes KDC), ces connexions en citent plusieurs "
                                        + kerberized.stream().map(DataConnection::getId).toList()));
                    }
                    // Lot K1, seconde partie : un moteur sans client Hadoop kerbérisé utilisable est refusé AVANT tout
                    // effet (le principal run/<projet> d'un KDC géré n'est pas encore créé).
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
                        // Lot K3 : aucune clé à ouvrir, pas même pour un test (rien n'est lu).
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
                                "connections : " + e.getMessage() + " (connexion " + c.getId() + ")"));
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
                        // Lot K2 (PR 3) : la clé de l'IDENTITÉ, décidée par l'identité du job au lancement (revue de #941, n° 1).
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

    /** ADR 0114, lot K3 : les infrastructures (lieu d'une identité {@code cluster-secret}) ; absent des tests à la main. */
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
     * ADR 0114, lot K3 : le ticket d'une identité {@code cluster-secret}. Rien n'est lu : ni le coffre, ni le Secret (aucun
     * appel à l'API Kubernetes) ; le gabarit fait monter le Secret par le kubelet dans un conteneur de la PLATEFORME.
     * <ul>
     *   <li>LIEU : le run part sur l'infrastructure de l'identité, et elle seule (400 {@code RUN_CONNECTION_INVALID}) ; la
     *       règle de lieu ({@link graal.systems.system.KerberosClusterSecrets#placementProblem}) est REJOUÉE : une
     *       infrastructure devenue partagée, sans namespace propre, ou dont le namespace est devenu celui d'une autre,
     *       est refusée ;</li>
     *   <li>contenu {@code keytab} : {@code kinit} + {@code krb5-renew} comme une keytab du coffre, krb5.conf et sortie
     *       vers les KDC du realm ; contenu {@code delegation-token} (K3b) : {@code hdfs} seulement, ni {@code kinit}, ni
     *       sidecar, ni krb5.conf, aucune sortie vers un KDC ; graal ne renouvelle pas les jetons.</li>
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
                    "connections : Hadoop delegation tokens (content delegation-token) serve hdfs connections only"));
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
                "connections : " + e.getMessage() + " (connexion " + c.getId() + ")")));
    }

    /**
     * Lot K3b : le {@code krb5.conf} d'un run à jetons de délégation — {@code [libdefaults]} SEULEMENT, le realm par défaut
     * et aucun KDC (ni section {@code [realms]}, ni DNS). L'UGI de Hadoop en authentification {@code kerberos} exige un realm
     * par défaut pour sa règle {@code auth_to_local} (« Can't get Kerberos realm … Cannot locate default realm » au premier
     * {@code hdfs dfs}, mesuré au banc k3d le 2026-11-25) ; sans KDC connu ni sortie réseau vers un KDC, aucun ticket ne
     * peut être demandé : seuls les jetons servent.
     */
    static String realmOnly(String realm) {
        if (realm == null || !realm.matches("^[A-Z0-9][A-Z0-9.-]{0,252}$")) {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("Hadoop delegation tokens: the realm of the principal is unreadable");
        }
        return "[libdefaults]\n  default_realm = " + realm + "\n  dns_lookup_kdc = false\n  dns_lookup_realm = false\n  rdns = false\n";
    }

    /** La règle de lieu, rejouée au lancement sur l'infrastructure lue (ou relue par son identifiant). */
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

    /** Ce qui fait l'identité d'une connexion kerbérisée citée : l'identité désignée, sinon le tuple d'avant. */
    private static Object identityKey(DataConnection k) {
        if (k.designatesKerberosIdentity()) {
            return List.of("identity", k.getKerberosIdentityId());
        }
        return java.util.Arrays.asList(k.getKerberosPrincipal(), k.getSecretId(), k.managedKerberos(),
                List.copyOf(new java.util.TreeSet<>(k.getKerberosKdcs() == null ? List.<String>of() : k.getKerberosKdcs())));
    }

    /**
     * Lot K2 (PR 3) : la règle de sortie vers le KDC GÉRÉ quand un principal de SERVICE cité est de son realm (un run sous
     * une keytab de l'AD vers un service du realm géré, à travers la confiance KG3) ; {@code null} sinon.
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

    /** Les identités Kerberos (écrire le kvno observé) ; absent des tests qui construisent ce composant à la main. */
    private ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> identities;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIdentities(ObjectProvider<graal.systems.system.adapter.KerberosIdentityRepositoryAdapter> identities) {
        this.identities = identities;
    }

    /**
     * Lot K2 (PR 3) : le kvno et les types de chiffrement OBSERVÉS dans la keytab d'une identité {@code keytab}, écrits À
     * PART quand ils ont changé (rotation dans l'AD : la console le montre). Un échec (keytab illisible, base absente)
     * est ignoré — le run part, {@code kinit} nommera une keytab fausse — et jamais journalisé avec la keytab ; les octets
     * décodés sont effacés.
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
                    LOG.debug("kvno observé de l'identité {} non écrit ({})", identity.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
    }

    /** Ce que la keytab (base64) dit du principal ; vide si elle est illisible. Octets décodés effacés. */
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
     * Lot KG1 : l'identité {@code run/<projet>} du KDC GÉRÉ du locataire — créée s'il le faut, KDC patché et attendu
     * ({@code ManagedKdcManagerInputPort#runIdentity}), keytab écrite par graal-api ({@code KdcKeys}) ; ensuite le même
     * chemin qu'une keytab fournie (Secret du run, init-container {@code kinit}, ticket en mémoire). La sortie du run vise
     * les pods du KDC sur {@value #MANAGED_KDC_POD_PORT} ({@link Resolved#egress}).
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

    /** {@code namespace}, {@code ports} et {@code podLabels} de la règle de sortie vers les pods du KDC géré. */
    static Map<String, Object> managedEgress(String kdc) {
        String host = kdc.contains(":") ? kdc.substring(0, kdc.lastIndexOf(':')) : kdc;
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("namespace", graal.systems.system.RunConnections.namespaceOf(host));
        rule.put("ports", List.of(MANAGED_KDC_POD_PORT));
        rule.put("podLabels", Map.of("app", host.substring(0, host.indexOf('.'))));
        return rule;
    }

    /** Le {@code krb5.conf} du run : realm et KDC de l'identité, {@code [domain_realm]} des connexions, durée demandée. */
    Krb5Conf conf(String realm, List<String> kdcs, List<DataConnection> kerberized) {
        return conf(realm, kdcs, null, kerberized);
    }

    /**
     * Lot K2 (PR 3) : le {@code krb5.conf} MULTI-REALM du run.
     * <ul>
     *   <li>{@code [realms]} : le realm de l'identité (ses KDC), puis ceux des principaux de service cités, résolus par
     *       (locataire, nom) parmi les realms déclarés et celui du KDC géré ({@code KerberosProjection#serviceRealms}) ;</li>
     *   <li>types de chiffrement, {@code ticket_lifetime} et {@code renew_lifetime} : ceux du realm de l'identité
     *       ({@code identityRealm}), le réglage de banc {@code graal.kerberos.run.ticket-lifetime} passant devant ;</li>
     *   <li>{@code [domain_realm]} : les hôtes déclarés des connexions dont le service est d'un realm rendu, puis les hôtes et
     *       suffixes ({@code .acme.fr}) que déclarent les realms rendus — un hôte exact d'une connexion l'emporte ;</li>
     *   <li>{@code [capaths]} : ceux du realm de l'identité.</li>
     * </ul>
     *
     * @param identityRealm le realm de l'identité EXPLICITE (déclaré ou projection du KDC géré) ; {@code null} pour une
     *                      connexion d'avant (AES par défaut, durée du KDC)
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
     * {@code [domain_realm]} : chaque hôte DÉCLARÉ (hôte, datanodes) d'une connexion kerbérisée citée → le realm de son
     * principal de service, quand c'est le realm du run (le seul dont le {@code krb5.conf} porte les KDC). Un principal de
     * service d'un autre realm (inter-realms) n'est pas déterminable ici — ni le KDC de ce realm, ni le chemin : rien
     * n'est posé pour ses hôtes, et le journal le dit. Hôtes exacts seulement, jamais un suffixe de domaine deviné.
     */
    static Map<String, String> domainRealm(String realm, List<DataConnection> kerberized) {
        return domainRealm(java.util.Set.of(realm), realm, kerberized);
    }

    /** Le même pour un {@code krb5.conf} multi-realm (lot K2) : un service de N'IMPORTE QUEL realm rendu. */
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
                    LOG.info("krb5.conf du run : connexion {} au principal de service du realm {} (run : {}), realm ni déclaré ni géré"
                                    + " — pas de [domain_realm] pour ses hôtes", c.getId(), serviceRealm, realm);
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

    /** L'hôte d'une entrée {@code hôte} ou {@code hôte:port}, en minuscules ; {@code null} pour une adresse IPv6. */
    private static String hostOnly(String value) {
        String v = value.strip().toLowerCase(java.util.Locale.ROOT);
        if (v.startsWith("[") || v.chars().filter(ch -> ch == ':').count() > 1) {
            return null;
        }
        int colon = v.indexOf(':');
        return colon < 0 ? v : v.substring(0, colon);
    }

    /**
     * ADR 0114, lot K4 : l'image de runtime (nom logique du ConfigMap, {@code graal.runtime.images.<nom>}) qui porte le
     * client du geste d'un test kerbérisé — {@code hdfs} (commande {@code hdfs}), le client Hive de Spark, les outils
     * Kafka. Vide : 501 {@code runtime-image/<nom>} par {@link RuntimeImageResolver#require}.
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
     * Les essais de {@code kinit} d'un run de TEST (lot K4) : 4 au lieu de 10. Un pod neuf n'est admis par la politique
     * réseau qu'après quelques secondes (premier essai toujours refusé sur k3s, mesuré) ; au-delà, l'appelant attend
     * sa réponse ({@code test-in-run.kerberos-timeout}) et un KDC injoignable doit se nommer avant.
     */
    static final int TEST_KINIT_TRIES = 4;

    /** La fonction coupée (501) d'un cluster trop ancien pour le sidecar natif {@code krb5-renew}. */
    static final String NATIVE_SIDECAR_FEATURE = "kerberos.native-sidecar";

    /**
     * Le sidecar NATIF ({@code restartPolicy: Always} d'un init-container) exige Kubernetes 1.29 ou plus (bêta active par
     * défaut ; GA en 1.33). Plus ancien, l'apiserver ÔTE le champ : {@code krb5-renew} devient un init-container ordinaire
     * qui ne finit jamais, et le pod reste en {@code Init} jusqu'à son échéance, keytab présente (revue sécurité du
     * 2026-11-22, n° 5). Un cluster de locataire trop ancien est donc refusé en 501 nommé ; une version illisible laisse
     * passer (dev et prod sont en 1.31), et le journal le dit. Appel bloquant : sur le fil de l'ordonnanceur, jamais une
     * boucle d'événements.
     */
    static void requireNativeSidecar(io.fabric8.kubernetes.client.KubernetesClient client) {
        io.fabric8.kubernetes.client.VersionInfo version;
        try {
            version = client.getKubernetesVersion();
        } catch (RuntimeException e) {
            LOG.warn("Version du cluster illisible ({}) : le sidecar Kerberos natif est supposé disponible", e.getMessage());
            return;
        }
        if (version != null && !supportsNativeSidecar(version.getMajor(), version.getMinor())) {
            LOG.warn("Cluster en Kubernetes {}.{} : pas de sidecar natif (≥ 1.29), run Kerberos refusé", version.getMajor(), version.getMinor());
            throw new graal.systems.core.FeatureDisabledException(NATIVE_SIDECAR_FEATURE);
        }
    }

    /** {@code major.minor} ≥ 1.29 ; une version illisible ({@code "1"}, {@code "31+"} se lisent) : vrai. */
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

    /** Un realm et ses KDC, AES seul, TCP seul, sans DNS ({@link Krb5Conf}) : catalogues hive des moteurs dédiés, tests. */
    static String krb5Conf(String realm, List<String> kdcs) {
        return Krb5Conf.of(realm, kdcs).render();
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KerberosConnections.class);
}
