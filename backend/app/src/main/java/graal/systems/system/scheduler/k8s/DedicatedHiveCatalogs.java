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
 * The {@code hive} catalog of a DEDICATED Trino (ADR 0106, lot H2c): a project's {@code hive-metastore}
 * connection and, optionally, the {@code hdfs} connection of the same project where its files live.
 *
 * <ul>
 *   <li>Attaching: the permission to WRITE the project ({@code /project/edit}), at engine creation — the
 *   engine's readers
 *       will read these tables; afterwards the catalog no longer changes ({@code
 *       DataWarehouseManager#sqlEngineChange}).</li>
 *   <li>Kerberos: a single identity (same principal, same keytab, same KDCs) for the metastore and HDFS. The
 *   keytab is
 *       re-read under the platform identity, bound to its connection's project and destination, label
 *       {@value LowCodeCredentials#SECRET_KEYTAB_LABEL} required; it goes to the engine's Secret, in the
 *       customer's namespace (ADR 0100), never into {@code graal-run}.</li>
 *   <li>Network: the metastore, its KDCs, the namenode (WebHDFS and RPC) and the declared datanodes, and
 *   nothing else.</li>
 * </ul>
 */
@Component
public class DedicatedHiveCatalogs {

    /** The name of the catalog in the engine, and of the {@code hive.properties} file. */
    public static final String CATALOG = "hive";
    /** The key of the engine's Secret that carries the keytab (base64). */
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

    /** What the engine receives: the template model, the keytab (or {@code null}), the {@code host:port} destinations. */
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

    /** The requester's permission (engine creation), then resolution; {@code catalog} absent: nothing. */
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
     * ADR 0114, K2 (PR 3, review of #941, no. 1): a catalog connection that designates a Kerberos identity only
     * gives its keytab to the engine if the REQUESTER reads the identity's secret ({@code /secret/read}) —
     * attaching someone else's connection is not enough.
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

    /** Without a check of the requester (deployment, after {@link #authorizeAndResolve}). */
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
                // ADR 0114, K2 (PR 3): Trino's Hive connector authenticates with a keytab (hive.metastore.client.keytab,
                // hive.hdfs.trino.keytab), never with a password; a `password` identity serves RUNS only.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a Kerberos identity of source password serves runs only; a dedicated engine (Trino) needs a keytab identity"));
            }
            if (used.stream().anyMatch(c -> c.getKerberosProjection() != null && c.getKerberosProjection().clusterSecret())) {
                // ADR 0114, K3: the key stays in a Secret of an infrastructure's namespace (graal never reads it);
                // it serves only the RUNS of that infrastructure, never a dedicated engine.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a Kerberos identity of source cluster-secret serves the runs of its infrastructure only; a dedicated engine (Trino) needs a keytab identity"));
            }
            try {
                RunConnections.requireOneKerberosIdentity(used);
            } catch (RuntimeException e) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("hive_catalog: " + e.getMessage()));
            }
            if (used.stream().anyMatch(DataConnection::managedKerberos)) {
                // Lot KG1: the identity of the managed KDC is that of a project's RUNS, never that of an engine.
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "hive_catalog: a kerberos_managed connection serves the runs of a project, not a dedicated engine"));
            }
            List<DataConnection> kerberized = used.stream().filter(DataConnection::kerberos).toList();
            // A designated identity (lot K2) has no secret_id in memory: its id makes the identity (List.of refuses null).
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

    /** The keytab, bound to the project, to the destination of ITS connection, and marked keytab; under the platform identity. */
    private Mono<String> keytab(Tenant tenant, String projectId, DataConnection c) {
        graal.systems.system.KerberosProjection projection = c.getKerberosProjection();
        if (projection != null && projection.explicit()) {
            // ADR 0114, K2 (PR 3): the keytab of an IDENTITY — bound to the project, keytab label and label of ITS realm.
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

    /** The model of {@code dwh.configmap.yaml.ftl}: values of a VALIDATED connection (hosts, principals on an allowlist). */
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
