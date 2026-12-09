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
import graal.systems.system.SparkOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Un job Spark qui cite une connexion {@code hive-metastore} ({@code options.connections}, ADR 0106, lot H2d) lit le
 * métastore du CLIENT : {@code spark_catalog} sur Hive, l'URI Thrift de la connexion, et avec Kerberos le principal du
 * service — le ticket vient de l'init-container {@code kinit} du run ({@link KerberosConnections}), l'egress du
 * métastore et de ses KDC de {@code RunConnections}. Remplace l'ancien enrichisseur, qui lisait une métadonnée de
 * locataire et posait la signature d'un métastore propriétaire, avec un jeton déposé dans une ConfigMap du run.
 *
 * <p>Calculé au LANCEMENT, jamais écrit dans le job : une connexion modifiée vaut pour le run suivant. Les clés posées
 * l'emportent sur celles du job (c'est la connexion qui dit où est le métastore). Un run cite au plus un métastore.</p>
 *
 * <p>Lot K1 (ADR 0114, 2026-11-14) : un job Spark qui cite une connexion {@code hdfs} kerbérisée ({@code kerberos_managed}
 * ou {@code kerberos_principal}) reçoit aussi {@value #NAMENODE_PRINCIPAL} = {@link DataConnection#effectiveServicePrincipal()}
 * (sans elle, le client HDFS échoue en « Failed to specify server's Kerberos principal name », banc K0 du 2026-11-09).
 * Cette clé-là est une valeur PAR DÉFAUT ({@link #JOB_WINS}) : une valeur non vide posée par le job est gardée. Plusieurs
 * connexions {@code hdfs} kerbérisées citées : posée si elles donnent toutes le même principal (le défaut
 * {@code nn/_HOST@REALM}, que Hadoop résout par namenode, compris) ; sinon RIEN — le client Hadoop ne lit qu'un principal
 * de namenode (aucune clé par nameservice côté client), en choisir un ferait échouer l'autre connexion en silence ; le job
 * pose alors la sienne (ou {@code spark.hadoop.dfs.namenode.kerberos.principal.pattern}).</p>
 */
@Component
public class HiveMetastoreConnections {

    /** Le principal du namenode pour le RPC HDFS, dérivé de la connexion {@code hdfs} kerbérisée citée (lot K1). */
    static final String NAMENODE_PRINCIPAL = "spark.hadoop.dfs.namenode.kerberos.principal";

    /** Les clés dérivées que le job garde quand il les pose lui-même (valeur non vide) : des défauts, pas des faits de la connexion. */
    static final Set<String> JOB_WINS = Set.of(NAMENODE_PRINCIPAL);

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(HiveMetastoreConnections.class);

    private final ObjectProvider<DataConnectionManagerInputPort> connections;

    public HiveMetastoreConnections(ObjectProvider<DataConnectionManagerInputPort> connections) {
        this.connections = connections;
    }

    /**
     * La configuration Spark du métastore cité et le principal du namenode d'une connexion {@code hdfs} kerbérisée citée,
     * ou vide (pas un job Spark, ou ni métastore ni HDFS kerbérisé cité).
     */
    public Mono<Map<String, String>> sparkConf(Tenant tenant, Job job) {
        List<String> ids = job.getOptions() == null ? null : job.getOptions().getConnections();
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (!(job.getOptions() instanceof SparkOptions) || ids == null || ids.isEmpty() || port == null) {
            return Mono.just(Map.of());
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .filter(c -> ids.contains(c.getId())
                        && (DataConnection.HIVE_METASTORE.equals(c.getType()) || DataConnection.HDFS.equals(c.getType())))
                .collectList()
                .flatMap(cited -> {
                    List<DataConnection> metastores = cited.stream().filter(c -> DataConnection.HIVE_METASTORE.equals(c.getType())).toList();
                    if (metastores.size() > 1) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                "connections : un run lit un seul métastore Hive, celui-ci en cite " + metastores.size()));
                    }
                    Map<String, String> conf = new LinkedHashMap<>(metastores.isEmpty() ? Map.of() : conf(metastores.getFirst()));
                    conf.putAll(hdfsConf(cited.stream().filter(c -> DataConnection.HDFS.equals(c.getType())).toList()));
                    return Mono.just(conf);
                });
    }

    /**
     * Lot K1 : le principal du namenode des connexions {@code hdfs} kerbérisées citées, s'il est UNIQUE ; vide sinon (aucune
     * connexion kerbérisée, ou des principaux différents — voir la classe).
     */
    static Map<String, String> hdfsConf(List<DataConnection> hdfs) {
        String principal = uniqueNamenodePrincipal(hdfs);
        return principal == null ? Map.of() : Map.of(NAMENODE_PRINCIPAL, principal);
    }

    /**
     * Le principal du namenode des connexions {@code hdfs} kerbérisées de la liste s'il est UNIQUE, {@code null} sinon
     * (aucune, ou plusieurs principaux différents : le client Hadoop n'en lit qu'un, le journal le dit). Partagé par le
     * {@code core-site.xml} des moteurs (lot K1, seconde partie : {@code KerberosConnections}).
     */
    static String uniqueNamenodePrincipal(List<DataConnection> connections) {
        List<String> principals = connections.stream()
                .filter(c -> DataConnection.HDFS.equals(c.getType()) && c.kerberos())
                .map(DataConnection::effectiveServicePrincipal).distinct().toList();
        if (principals.size() > 1) {
            LOGGER.info("Kerberos : {} principaux de namenode parmi les connexions hdfs citées, dfs.namenode.kerberos.principal non posé (au job de le fixer)",
                    principals.size());
        }
        return principals.size() == 1 ? principals.getFirst() : null;
    }

    /**
     * Les clés Spark d'un métastore : valeurs d'une connexion VALIDÉE (hôte, principaux en liste blanche). Un métastore
     * 4.x ({@code hive_version} {@code 4}) ne sert plus {@code get_table}, que le client intégré de Spark (2.3.9) appelle :
     * le catalogue de session charge alors le client Hive 3.1.3 ISOLÉ de l'image {@code spark-py}, qui appelle
     * {@code get_table_req} (mesuré le 2026-11-07 contre un vrai 4.0.1 : lecture, partitions, copy, snapshot, add_files).
     * Une image sans ce client échoue au premier accès au métastore, en nommant {@code spark.sql.hive.metastore.jars}.
     */
    static Map<String, String> conf(DataConnection metastore) {
        Map<String, String> conf = new LinkedHashMap<>();
        conf.put("spark.sql.catalogImplementation", "hive");
        conf.put("spark.hadoop.hive.metastore.uris",
                "thrift://" + metastore.getHost().strip().toLowerCase(Locale.ROOT) + ":" + metastore.effectivePort());
        if (metastore.hive4()) {
            conf.put("spark.sql.hive.metastore.version", "3.1.3");
            conf.put("spark.sql.hive.metastore.jars", "path");
            conf.put("spark.sql.hive.metastore.jars.path", DataConnection.HIVE_4_CLIENT_JARS);
        }
        if (metastore.kerberos()) {
            conf.put("spark.hadoop.hive.metastore.sasl.enabled", "true");
            conf.put("spark.hadoop.hive.metastore.kerberos.principal", metastore.effectiveServicePrincipal());
            conf.put("spark.hadoop.hadoop.security.authentication", "kerberos");
        }
        return conf;
    }

    /**
     * Le job EN MÉMOIRE du run reçoit la configuration des connexions (une nouvelle table {@code conf}, jamais réécrite en
     * base) : celle du métastore l'emporte, une clé de {@link #JOB_WINS} posée non vide par le job est gardée.
     */
    static void apply(Job job, Map<String, String> conf) {
        if (conf.isEmpty() || !(job.getOptions() instanceof SparkOptions options)) {
            return;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (options.getConf() != null) {
            merged.putAll(options.getConf());
        }
        conf.forEach((key, value) -> {
            String own = merged.get(key);
            if (!JOB_WINS.contains(key) || own == null || own.isBlank()) {
                merged.put(key, value);
            }
        });
        options.setConf(merged);
    }
}
