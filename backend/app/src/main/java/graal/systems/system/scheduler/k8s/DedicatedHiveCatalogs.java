package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.DataConnection;
import graal.systems.system.HiveCatalog;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.RunConnections;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Le catalogue {@code hive} d'un Trino DÉDIÉ (ADR 0106, lot H2c) : la connexion {@code hive-metastore} d'un projet et,
 * facultative, la connexion {@code hdfs} du même projet où ses fichiers vivent.
 *
 * <ul>
 *   <li>Rattacher : le droit d'ÉCRIRE le projet ({@code /project/edit}), à la création du moteur — les lecteurs du moteur
 *       liront ces tables ; ensuite le catalogue ne change plus ({@code DataWarehouseManager#sqlEngineChange}).</li>
 *   <li>Kerberos : une seule identité (même principal, même keytab, mêmes KDC) pour le métastore et HDFS. La keytab est
 *       relue sous l'identité de la plateforme, liée au projet et à la destination de sa connexion, label
 *       {@value LowCodeCredentials#SECRET_KEYTAB_LABEL} exigé ; elle part au Secret du moteur, dans le namespace du client
 *       (ADR 0100), jamais dans {@code graal-run}.</li>
 *   <li>Réseau : le métastore, ses KDC, le namenode (WebHDFS et RPC) et les datanodes déclarés, et rien d'autre.</li>
 * </ul>
 */
@Component
public class DedicatedHiveCatalogs {

    /** Le nom du catalogue dans le moteur, et du fichier {@code hive.properties}. */
    public static final String CATALOG = "hive";
    /** La clé du Secret du moteur qui porte la keytab (base64). */
    static final String KEYTAB_KEY = "krb5.keytab";

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final SecretManagerInputPort secrets;
    private final RbacService rbacService;
    private final String issuers;

    public DedicatedHiveCatalogs(ObjectProvider<DataConnectionManagerInputPort> connections, SecretManagerInputPort secrets,
                                 RbacService rbacService, @Value("${keycloak.issuers:}") String issuers) {
        this.connections = connections;
        this.secrets = secrets;
        this.rbacService = rbacService;
        this.issuers = issuers;
    }

    /** Ce que le moteur reçoit : le modèle du gabarit, la keytab (ou {@code null}), les destinations {@code hôte:port}. */
    public record Resolved(Map<String, Object> model, String keytab, Set<String> destinations, Set<String> realmKdcs) {
        public Resolved(Map<String, Object> model, String keytab, Set<String> destinations) {
            this(model, keytab, destinations, Set.of());
        }

        public Resolved {
            realmKdcs = realmKdcs == null ? Set.of() : Set.copyOf(realmKdcs);
        }

        @Override
        public String toString() {
            return "Resolved[model=" + this.model + ", destinations=" + this.destinations + "]";
        }
    }

    /** Le droit du demandeur (création du moteur), puis la résolution ; {@code catalog} absent : rien. */
    public Mono<Resolved> authorizeAndResolve(Tenant tenant, HiveCatalog catalog) {
        if (catalog == null) {
            return Mono.empty();
        }
        if (StringUtils.isAnyBlank(catalog.getProjectId(), catalog.getMetastoreConnectionId())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                    "hive_catalog needs project_id and metastore_connection_id"));
        }
        return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, catalog.getProjectId(), CommonActions.PROJECT_EDIT),
                Mono.defer(() -> identitySecretsReadable(tenant, catalog).then(Mono.defer(() -> resolve(tenant, catalog)))));
    }

    /**
     * ADR 0114, K2 (PR 3, revue de #941, n° 1) : une connexion du catalogue qui désigne une identité Kerberos ne donne sa
     * keytab au moteur que si le DEMANDEUR lit le secret de l'identité ({@code /secret/read}) — rattacher la connexion
     * d'une autre ne suffit pas.
     */
    private Mono<Void> identitySecretsReadable(Tenant tenant, HiveCatalog catalog) {
        DataConnectionManagerInputPort port = this.connections.getIfAvailable();
        if (port == null) {
            return Mono.empty();
        }
        Set<String> ids = new LinkedHashSet<>();
        ids.add(catalog.getMetastoreConnectionId());
        if (StringUtils.isNotBlank(catalog.getHdfsConnectionId())) {
            ids.add(catalog.getHdfsConnectionId());
        }
        return port.internalFindConnections(tenant, catalog.getProjectId())
                .filter(c -> ids.contains(c.getId()) && c.getKerberosProjection() != null && c.getKerberosProjection().explicit()
                        && c.getKerberosProjection().identity().getSecretId() != null)
                .map(c -> c.getKerberosProjection().identity().getSecretId())
                .distinct()
                .concatMap(secretId -> this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.SECRET, secretId, CommonActions.SECRET_READ),
                        Mono.just(secretId)))
                .then();
    }

    /** Sans contrôle du demandeur (déploiement, après {@link #authorizeAndResolve}). */
    public Mono<Resolved> resolve(Tenant tenant, HiveCatalog catalog) {
        if (catalog == null) {
            return Mono.empty();
        }
        DataConnectionManagerInputPort port = this.connections.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("datawarehouse.hive-catalog"));
        }
        return port.internalFindConnections(tenant, catalog.getProjectId()).collectMap(DataConnection::getId).flatMap(byId -> {
            DataConnection metastore = byId.get(catalog.getMetastoreConnectionId());
            if (metastore == null || !DataConnection.HIVE_METASTORE.equals(metastore.getType())) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog.metastore_connection_id must be a hive-metastore connection of project " + catalog.getProjectId()));
            }
            DataConnection hdfs = null;
            if (StringUtils.isNotBlank(catalog.getHdfsConnectionId())) {
                hdfs = byId.get(catalog.getHdfsConnectionId());
                if (hdfs == null || !DataConnection.HDFS.equals(hdfs.getType())) {
                    return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                            "hive_catalog.hdfs_connection_id must be an hdfs connection of project " + catalog.getProjectId()));
                }
            }
            List<DataConnection> used = new ArrayList<>();
            used.add(metastore);
            if (hdfs != null) {
                used.add(hdfs);
            }
            if (used.stream().anyMatch(c -> c.designatesKerberosIdentity() && c.getKerberosProjection() == null && !c.managedKerberos())) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a connection designates a Kerberos identity (kerberos_identity_id) that a dedicated engine cannot use"));
            }
            if (used.stream().anyMatch(c -> c.getKerberosProjection() != null && c.getKerberosProjection().password())) {
                // ADR 0114, K2 (PR 3) : le connecteur Hive de Trino s'authentifie par une keytab (hive.metastore.client.keytab,
                // hive.hdfs.trino.keytab), jamais par un mot de passe ; une identité `password` sert les RUNS seulement.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a Kerberos identity of source password serves runs only; a dedicated engine (Trino) needs a keytab identity"));
            }
            if (used.stream().anyMatch(c -> c.getKerberosProjection() != null && c.getKerberosProjection().clusterSecret())) {
                // ADR 0114, K3 : la clé reste dans un Secret du namespace d'une infrastructure (graal ne la lit jamais) ;
                // elle ne sert que les RUNS de cette infrastructure, jamais un moteur dédié.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a Kerberos identity of source cluster-secret serves the runs of its infrastructure only; a dedicated engine (Trino) needs a keytab identity"));
            }
            try {
                RunConnections.requireOneKerberosIdentity(used);
            } catch (RuntimeException e) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("hive_catalog: " + e.getMessage()));
            }
            if (used.stream().anyMatch(DataConnection::managedKerberos)) {
                // Lot KG1 : l'identité du KDC géré est celle des RUNS d'un projet, jamais celle d'un moteur.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a kerberos_managed connection serves the runs of a project, not a dedicated engine"));
            }
            List<DataConnection> kerberized = used.stream().filter(DataConnection::kerberos).toList();
            // Une identité désignée (lot K2) n'a pas de secret_id en mémoire : son id fait l'identité (List.of refuse null).
            if (kerberized.stream().map(k -> k.designatesKerberosIdentity() ? List.of("identity", k.getKerberosIdentityId())
                            : java.util.Arrays.asList(k.getKerberosPrincipal(), k.getSecretId(), List.copyOf(new TreeSet<>(k.getKerberosKdcs()))))
                    .distinct().count() > 1) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: the metastore and HDFS must share one Kerberos identity (principal, keytab, KDC)"));
            }
            RunConnections.Destinations opened = RunConnections.of(used);
            Set<String> destinations = new LinkedHashSet<>(opened.hostPorts());
            Map<String, Object> model = model(metastore, hdfs);
            if (kerberized.isEmpty()) {
                return Mono.just(new Resolved(model, null, destinations, opened.realmKdcs()));
            }
            DataConnection identity = kerberized.getFirst();
            return keytab(tenant, catalog.getProjectId(), identity)
                    .map(keytab -> new Resolved(model, keytab, destinations, opened.realmKdcs()));
        });
    }

    /** La keytab, liée au projet, à la destination de SA connexion, et marquée keytab ; sous l'identité de la plateforme. */
    private Mono<String> keytab(Tenant tenant, String projectId, DataConnection c) {
        graal.systems.system.KerberosProjection projection = c.getKerberosProjection();
        if (projection != null && projection.explicit()) {
            // ADR 0114, K2 (PR 3) : la keytab d'une IDENTITÉ — liée au projet, label de keytab et de SON realm.
            String realm = projection.realm().getName();
            String secretId = projection.identity().getSecretId();
            return SystemAuthentications.runAsSystem(this.secrets.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                    .filter(secret -> secret.getData() != null && !graal.systems.system.HeldSecrets.isHeld(secret)
                            && (secret.getLabels() == null || !secret.getLabels().containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL))
                            && LowCodeSecrets.kerberosKeyOf(secret, projectId, false, realm))
                    .map(Secret::getData)
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("hive_catalog: the keytab of the"
                            + " Kerberos identity of connection " + c.getId() + " must be a secret of project " + projectId + " labelled "
                            + LowCodeCredentials.SECRET_KEYTAB_LABEL + "=true and " + LowCodeCredentials.SECRET_REALM_LABEL + "=" + realm)));
        }
        Mono<String> refused = Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                "hive_catalog: the keytab of connection " + c.getId() + " must be a secret of project " + projectId
                        + " bound to " + c.destination() + " and labelled " + LowCodeCredentials.SECRET_KEYTAB_LABEL + "=true"));
        return SystemAuthentications.runAsSystem(this.secrets.findSecretById(tenant, c.getSecretId()), tenant.getId(), this.issuers)
                .filter(secret -> bound(secret, projectId, c.destination()))
                .map(Secret::getData)
                .switchIfEmpty(refused);
    }

    static boolean bound(Secret secret, String projectId, String destination) {
        Map<String, String> labels = secret.getLabels();
        return labels != null && secret.getData() != null
                && Objects.equals(projectId, labels.get(LowCodeCredentials.PROJECT_LABEL))
                && destination != null && destination.equalsIgnoreCase(labels.get(LowCodeCredentials.SECRET_HOST_LABEL))
                && "true".equals(labels.get(LowCodeCredentials.SECRET_KEYTAB_LABEL))
                && !labels.containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL);
    }

    /** Le modèle de {@code dwh.configmap.yaml.ftl} : valeurs d'une connexion VALIDÉE (hôtes, principaux en liste blanche). */
    static Map<String, Object> model(DataConnection metastore, DataConnection hdfs) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("catalog", CATALOG);
        model.put("metastoreUri", "thrift://" + metastore.getHost().strip().toLowerCase(java.util.Locale.ROOT) + ":" + metastore.effectivePort());
        DataConnection identity = metastore.kerberos() ? metastore : hdfs != null && hdfs.kerberos() ? hdfs : null;
        if (identity != null) {
            Map<String, Object> kerberos = new LinkedHashMap<>();
            kerberos.put("principal", identity.getKerberosPrincipal());
            kerberos.put("krb5Conf", KerberosConnections.krb5Conf(identity.kerberosRealm(), identity.getKerberosKdcs()));
            kerberos.put("metastore", metastore.kerberos());
            kerberos.put("metastorePrincipal", metastore.kerberos() ? metastore.effectiveServicePrincipal() : null);
            kerberos.put("hdfs", hdfs != null && hdfs.kerberos());
            model.put("kerberos", kerberos);
        }
        model.put("hdfs", hdfs != null);
        return model;
    }
}
