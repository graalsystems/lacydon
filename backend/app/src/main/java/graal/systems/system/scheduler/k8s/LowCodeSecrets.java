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
import graal.systems.system.ConnectionSecrets;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The secrets that a low-code DAG references (SQL {@code password}, Azure {@code sas_token}, in the
 * form {@code ${secret:<id>}}) — debt 34, 2026-10-02. Before, these values were LITERALS of the
 * DAG: in the database, in the generated code, the archive and the pod.
 *
 * <h2>Who is checked: the JOB'S IDENTITY, not the launcher of the run</h2>
 * <p>Same rule as {@link LowCodeS3Credentials} (security review of 2026-09-30, point 1): a
 * secret is handed over only if the job's identity carries, through ITS OWN assignments alone, {@code
 * /secret/read} on it. The launcher, whatever their permissions, does not enter into the decision: otherwise an
 * author would write the id of a secret they cannot read, and an administrator launching the job would deliver
 * it to them in the pod. Once the decision is made, the secret is opened under system
 * authentication. Every refusal returns the same 400 {@code LOWCODE_SECRET}, which does not say which of the
 * criteria is missing (it does not reveal that a secret exists).</p>
 *
 * <p>Never handed over: the secrets of a bucket (label {@code bucket}, they have their own path,
 * limited to the project), and no secret to the cluster of a device (ADR 0025 "external cluster").</p>
 *
 * <h2>Bound to a project and a destination (security review of 2026-10-02, points 2 and 3)</h2>
 * <p>The identity's permission is not enough: inheriting a tenant role (or a wildcard) would
 * open all secrets to it. A secret is handed over only if it also carries the label
 * {@code graal.systems/project} = the job's project (same rule as for S3 keys), and the label
 * {@value LowCodeCredentials#SECRET_HOST_LABEL} = the destination that the frozen definition makes it
 * open ({@code host:port} of a database, {@code account.blob.core.windows.net} for Azure). Without that,
 * the DAG would choose the host — and send the password there. Both labels are immutable
 * ({@code SecretManager}).</p>
 *
 * <p>The definition read is the one FROZEN in the run (it is what the init container translates),
 * failing that the job's. The generated code reads {@code LOWCODE_SECRET_<ID>}; the value goes into the
 * run's Secret under the same key, read through {@code secretKeyRef} ({@code job.yaml.ftl}).</p>
 */
@Slf4j
@Component
public class LowCodeSecrets {

    /** Beyond that, refusal: a DAG needs no more, and each one costs an RBAC decision. */
    static final int MAX_SECRETS = 16;

    private final SecretManagerInputPort secretManagerInputPort;
    private final RbacService rbacService;
    private final String issuers;
    /** Lot L07: the project's connections, the only thing that opens a secretless destination (HDFS, public API). */
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataConnectionManagerInputPort> connections;

    public LowCodeSecrets(SecretManagerInputPort secretManagerInputPort, RbacService rbacService,
                          @Value("${keycloak.issuers:}") String issuers,
                          org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataConnectionManagerInputPort> connections) {
        this.secretManagerInputPort = secretManagerInputPort;
        this.rbacService = rbacService;
        this.issuers = issuers;
        this.connections = connections;
    }

    /**
     * The secretless destinations of the DAG ({@link LowCodeCredentials#connectorHosts}) that the project
     * DECLARES with a connection (same type, same host, same port); an undeclared destination gets the
     * run refused, naming it.
     */
    Mono<Set<String>> declaredConnectorHosts(Tenant tenant, Job job, JsonNode definition) {
        Set<String> wanted = LowCodeCredentials.connectorHosts(definition);
        graal.systems.system.port.DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        if (wanted.isEmpty()) {
            return Mono.just(Set.of());
        }
        if (port == null) {
            return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException("No data connection service: the destinations " + wanted + " cannot be opened"));
        }
        return port.internalFindConnections(tenant, job.getProjectId()).collectList().flatMap(list -> {
            Set<String> declared = new java.util.LinkedHashSet<>();
            for (graal.systems.system.DataConnection c : list) {
                String d = c.destination();
                if (d != null) {
                    declared.add(d);
                }
                if (graal.systems.system.DataConnection.HDFS.equals(c.getType()) && c.getHost() != null) {
                    declared.add(c.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + (c.getRpcPort() == null ? 8020 : c.getRpcPort()));
                }
            }
            Set<String> missing = new java.util.LinkedHashSet<>(wanted);
            missing.removeAll(declared);
            if (!missing.isEmpty()) {
                return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException("The destinations " + missing
                        + " of this low-code DAG are not data connections of project " + job.getProjectId()
                        + ": declare them (POST /projects/{projectId}/connections) before running"));
            }
            // The datanode of a single-node HDFS, on the host of the declared namenode (checked above).
            Set<String> opened = new java.util.LinkedHashSet<>(wanted);
            opened.addAll(LowCodeCredentials.hdfsDatanodeHosts(definition));
            return Mono.just(opened);
        });
    }

    /**
     * @param env   environment variable → plaintext value (run Secret only)
     * @param hosts the destinations ({@code host:port}) of these secrets, for the run's egress (and only it)
     */
    public record Resolved(Map<String, String> env, Set<String> hosts) {
        public static final Resolved NONE = new Resolved(Map.of(), Set.of());

        @Override
        public String toString() {
            return "Resolved[" + this.env.keySet() + " → " + this.hosts + "]";
        }
    }

    /** The DAG's secrets and their destinations; {@link Resolved#NONE} without a reference. */
    public Mono<Resolved> resolve(Tenant tenant, Job job, JobRun jobRun) {
        if (!(job.getOptions() instanceof LowCodeOptions options)) {
            return Mono.just(Resolved.NONE);
        }
        JsonNode definition = frozenOrCurrent(jobRun, options);
        Set<String> ids = LowCodeCredentials.secretIds(definition);
        Map<String, Set<String>> hosts = LowCodeCredentials.secretHosts(definition);
        if (ids.isEmpty()) {
            // Lot L07: a DAG without a secret can still open destinations declared by the project.
            if (StringUtils.isNotBlank(jobRun.getDeviceId())) {
                return Mono.just(Resolved.NONE);
            }
            return declaredConnectorHosts(tenant, job, definition)
                    .map(extra -> extra.isEmpty() ? Resolved.NONE : new Resolved(Map.of(), extra));
        }
        if (ids.size() > MAX_SECRETS) {
            return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException(
                    "A low-code DAG references at most " + MAX_SECRETS + " secrets, this one " + ids.size()));
        }
        if (StringUtils.isNotBlank(jobRun.getDeviceId())) {
            return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException(
                    "The secrets of a low-code DAG are never sent to the cluster of a device"));
        }
        String identityId = job.getIdentityId();
        return Flux.fromIterable(ids)
                .concatMap(id -> secret(tenant, job, identityId, id, hosts.getOrDefault(id, Set.of()))
                        .map(value -> Map.entry(LowCodeCredentials.secretEnv(id), value)))
                .collectList()
                .zipWith(declaredConnectorHosts(tenant, job, definition))
                .map(t -> {
                    Map<String, String> data = new LinkedHashMap<>();
                    t.getT1().forEach(e -> data.put(e.getKey(), e.getValue()));
                    Set<String> destinations = new java.util.LinkedHashSet<>();
                    ids.forEach(id -> destinations.addAll(hosts.getOrDefault(id, Set.of())));
                    destinations.addAll(t.getT2());
                    return new Resolved(data, destinations);
                });
    }

    /**
     * A platform secret for the job's identity, bound to the job's project and to the destination {@code host}
     * ({@code host:port}) — the SAME rules as for a DAG: also serves the password of the connection of a Sqoop
     * job ({@link SqoopConnections}).
     */
    Mono<String> boundSecret(Tenant tenant, Job job, String id, String host) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), true, true);
    }

    /**
     * Like {@link #boundSecret}, the value staying in base64: for a BINARY value, the keytab of a kerberized
     * {@code hdfs} connection ({@link KerberosConnections}), which decoding to text would corrupt.
     */
    Mono<String> boundSecretData(Tenant tenant, Job job, String id, String host) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), false, true);
    }

    /**
     * ADR 0114, lot K2 (PR 3): the key of a Kerberos IDENTITY of the project ({@code kerberos_identity_id}) for the
     * run's Secret — keytab (base64) or password (base64 of its value), never decoded here. The rules of a vault
     * keytab (ADR 0109), re-read AT LAUNCH and decided by the JOB'S IDENTITY, never by the launcher or by the
     * creator of the identity (security review of #941, no. 1: an editor without {@code /secret/read} who
     * designates someone else's identity does not read its keytab):
     * <ul>
     *   <li>the job's identity carries {@code /secret/read} on the secret;</li>
     *   <li>the secret carries {@code graal.systems/project} = the job's project, the label of ITS source
     *       ({@value LowCodeCredentials#SECRET_KEYTAB_LABEL} or {@value LowCodeCredentials#SECRET_PASSWORD_LABEL},
     *       never both) and {@value LowCodeCredentials#SECRET_REALM_LABEL} = the identity's realm (it replaces
     *       {@code lowcode-host});</li>
     *   <li>neither a bucket secret nor a HELD secret ({@code HeldSecrets}).</li>
     * </ul>
     * Every refusal: the same 400 {@code LOWCODE_SECRET}, which does not say which of the criteria is missing.
     */
    Mono<String> kerberosSecret(Tenant tenant, Job job, String secretId, String source, String realm) {
        boolean password = graal.systems.system.KerberosIdentity.PASSWORD.equals(source);
        String label = password ? LowCodeCredentials.SECRET_PASSWORD_LABEL : LowCodeCredentials.SECRET_KEYTAB_LABEL;
        Mono<String> refused = Mono.error(() -> StandardErrorCodes.LOWCODE_SECRET.wrapAsException(
                "No secret " + secretId + " is usable by the identity of job " + job.getId() + " for its Kerberos identity: it must grant this"
                        + " identity /secret/read, carry the label " + LowCodeCredentials.PROJECT_LABEL + "=" + job.getProjectId()
                        + ", " + label + "=true and " + LowCodeCredentials.SECRET_REALM_LABEL + "=" + realm));
        String identityId = job.getIdentityId();
        if (StringUtils.isAnyBlank(identityId, secretId, realm)) {
            return refused;
        }
        return this.rbacService.hasPermission(tenant, Scope.of(CommonActions.SECRET, secretId, CommonActions.SECRET_READ), "client", identityId)
                .defaultIfEmpty(false)
                .flatMap(granted -> granted
                        ? SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, secretId), tenant.getId(), this.issuers)
                        : Mono.<Secret>empty())
                .filter(LowCodeSecrets::deliverable)
                .filter(secret -> !graal.systems.system.HeldSecrets.isHeld(secret))
                .filter(secret -> kerberosKeyOf(secret, job.getProjectId(), password, realm))
                .map(Secret::getData)
                .filter(StringUtils::isNotBlank)
                .switchIfEmpty(refused);
    }

    /** The labels of a Kerberos identity key: this project, THIS source only, THIS realm. */
    static boolean kerberosKeyOf(Secret secret, String projectId, boolean password, String realm) {
        Map<String, String> labels = secret.getLabels();
        if (labels == null || StringUtils.isBlank(projectId) || !projectId.equals(labels.get(LowCodeCredentials.PROJECT_LABEL))) {
            return false;
        }
        boolean keytab = "true".equals(labels.get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
        boolean pw = "true".equals(labels.get(LowCodeCredentials.SECRET_PASSWORD_LABEL));
        return (password ? pw && !keytab : keytab && !pw) && realm != null && realm.equals(labels.get(LowCodeCredentials.SECRET_REALM_LABEL));
    }

    private Mono<String> secret(Tenant tenant, Job job, String identityId, String id, Set<String> hosts) {
        return secret(tenant, job, identityId, id, hosts, true, false);
    }

    /**
     * The connections BOUND to a job (ADR 0109, {@link ConnectionBindings}): the same rules, without exception —
     * the job's IDENTITY carries {@code /secret/read} on the secret (including the one, created by graal, of the
     * platform connection of a managed warehouse: reading the warehouse is not enough, review of 2026-11-05), the
     * secret carries the labels of the project and the destination, it is neither a bucket secret nor a keytab —
     * and the refusal that the caller names.
     */
    Mono<String> boundSecret(Tenant tenant, Job job, String id, String host, java.util.function.Supplier<RuntimeException> refusal) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), true,
                Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ), refusal, true);
    }

    /**
     * {@link #boundSecret} of an {@code http} connection in OAuth mode (ADR 0112, review of 2026-11-05): the secret
     * ALSO carries the label {@value LowCodeCredentials#SECRET_API_HOST_LABEL} = {@code apiHost}, the token's
     * destination.
     */
    Mono<String> boundSecret(Tenant tenant, Job job, String id, String host, String apiHost, java.util.function.Supplier<RuntimeException> refusal) {
        if (StringUtils.isBlank(apiHost) || StringUtils.isBlank(host) || StringUtils.isBlank(job.getIdentityId())) {
            return Mono.error(refusal);
        }
        return this.rbacService.hasPermission(tenant, Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ), "client", job.getIdentityId())
                .defaultIfEmpty(false)
                .flatMap(granted -> granted
                        ? SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, id), tenant.getId(), this.issuers)
                        : Mono.<Secret>empty())
                .filter(LowCodeSecrets::deliverable)
                .filter(secret -> !isKerberosKey(secret))
                .filter(secret -> boundTo(secret, job.getProjectId(), host))
                .filter(secret -> secret.getLabels() != null && apiHost.equalsIgnoreCase(secret.getLabels().get(LowCodeCredentials.SECRET_API_HOST_LABEL)))
                .map(secret -> ConnectionSecrets.text(id, secret.getData()))
                .switchIfEmpty(Mono.error(refusal));
    }

    /** {@code ofConnection}: the secret of a bound connection, not one that a DAG names. */
    private Mono<String> secret(Tenant tenant, Job job, String identityId, String id, Set<String> hosts, boolean decode,
                                boolean ofConnection) {
        return secret(tenant, job, identityId, id, hosts, decode, Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ),
                () -> StandardErrorCodes.LOWCODE_SECRET.wrapAsException(
                        "No secret " + id + " is usable by the identity of job " + job.getId()
                                + ": it must grant this identity /secret/read, carry the label " + LowCodeCredentials.PROJECT_LABEL
                                + "=" + job.getProjectId() + " and the label " + LowCodeCredentials.SECRET_HOST_LABEL
                                + " of the destination the DAG opens with it"), ofConnection);
    }

    private Mono<String> secret(Tenant tenant, Job job, String identityId, String id, Set<String> hosts, boolean decode,
                                Scope grant, java.util.function.Supplier<RuntimeException> refusal, boolean ofConnection) {
        Mono<String> refused = Mono.error(refusal);
        if (StringUtils.isBlank(identityId) || hosts.size() != 1) {
            return refused;
        }
        String host = hosts.iterator().next();
        return this.rbacService.hasPermission(tenant, grant, "client", identityId)
                .defaultIfEmpty(false)
                .flatMap(granted -> granted
                        ? SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, id), tenant.getId(), this.issuers)
                        : Mono.<Secret>empty())
                .filter(LowCodeSecrets::deliverable)
                // A Kerberos key (keytab, identity password: ADR 0114) never leaves as LOWCODE_SECRET_*, as
                // binding.* or as a Sqoop password; the binary path hands over ONLY keytabs.
                .filter(secret -> decode ? !isKerberosKey(secret) : isKeytab(secret) && !isKerberosPassword(secret))
                .filter(secret -> boundTo(secret, job.getProjectId(), host))
                .flatMap(secret -> {
                    if (!decode) {
                        return Mono.fromCallable(() -> ConnectionSecrets.binary(id, secret.getData()));
                    }
                    if (ofConnection) {
                        return Mono.fromCallable(() -> ConnectionSecrets.text(id, secret.getData()));
                    }
                    try {
                        return Mono.just(LowCodeS3Credentials.decode(secret.getData()));
                    } catch (IllegalArgumentException e) {
                        // The value of a secret is the BASE64 of its content (POST /secrets, field data): a value set
                        // in plaintext came out as a 500 "Illegal base64 character" at run launch (K0 test bench, 2026-11-24).
                        return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException("The value of secret " + id
                                + " is not base64 (the data of a secret is the base64 of its content): it cannot be handed to the run"));
                    }
                })
                .switchIfEmpty(refused);
    }

    /** A bucket secret has its own path, limited to the project ({@link LowCodeS3Credentials}): never through here. */
    static boolean deliverable(Secret secret) {
        return secret.getData() != null
                && (secret.getLabels() == null || !secret.getLabels().containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL));
    }

    /**
     * A keytab ({@value LowCodeCredentials#SECRET_KEYTAB_LABEL}) only leaves through {@link #boundSecretData}, to
     * the {@code kinit} init container; and that path hands over ONLY keytabs.
     */
    static boolean isKeytab(Secret secret) {
        return secret.getLabels() != null && "true".equals(secret.getLabels().get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
    }

    /** The password of a Kerberos identity ({@value LowCodeCredentials#SECRET_PASSWORD_LABEL}, ADR 0114 lot K2). */
    static boolean isKerberosPassword(Secret secret) {
        return secret.getLabels() != null && "true".equals(secret.getLabels().get(LowCodeCredentials.SECRET_PASSWORD_LABEL));
    }

    /**
     * A Kerberos key, keytab or password: never handed over as a DAG secret ({@code LOWCODE_SECRET_*}), a
     * binding secret ({@code binding.*}) or a Sqoop password, even if it also carries {@code lowcode-host} (gap no.
     * 3
     * of the K2 resources PR); it goes only to the {@code kinit} init container.
     */
    static boolean isKerberosKey(Secret secret) {
        return isKeytab(secret) || isKerberosPassword(secret);
    }

    /** The secret designates THIS project and THIS destination, through its immutable labels. */
    static boolean boundTo(Secret secret, String projectId, String host) {
        Map<String, String> labels = secret.getLabels();
        return labels != null
                && StringUtils.isNotBlank(projectId) && projectId.equals(labels.get(LowCodeCredentials.PROJECT_LABEL))
                && StringUtils.isNotBlank(host) && host.equalsIgnoreCase(labels.get(LowCodeCredentials.SECRET_HOST_LABEL));
    }

    private static JsonNode frozenOrCurrent(JobRun jobRun, LowCodeOptions options) {
        if (jobRun.getMetadata() != null && jobRun.getMetadata().any().get(LowCodeCredentials.RUN_DEFINITION) instanceof String frozen) {
            return LowCodeCredentials.parse(frozen);
        }
        return options.getDefinition();
    }
}
