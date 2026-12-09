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
 * Les secrets qu'un DAG low-code référence ({@code password} SQL, {@code sas_token} Azure, sous la
 * forme {@code ${secret:<id>}}) — dette 34, 2026-10-02. Avant, ces valeurs étaient des LITTÉRAUX du
 * DAG : en base, dans le code généré, l'archive et le pod.
 *
 * <h2>Qui est vérifié : l'IDENTITÉ DU JOB, pas le lanceur du run</h2>
 * <p>Même règle que {@link LowCodeS3Credentials} (revue de sécurité du 2026-09-30, point 1) : un
 * secret n'est remis que si l'identité du job porte, par SES SEULES affectations, {@code /secret/read}
 * sur lui. Le lanceur, quels que soient ses droits, n'entre pas dans la décision : sinon un auteur
 * écrirait l'id d'un secret qu'il ne peut pas lire, et un administrateur qui lance le job le lui
 * livrerait dans le pod. Une fois la décision prise, le secret est ouvert sous l'authentification
 * système. Tout refus rend le même 400 {@code LOWCODE_SECRET}, qui ne dit pas lequel des critères
 * manque (il ne révèle pas qu'un secret existe).</p>
 *
 * <p>Ne sont jamais remis : les secrets d'un bucket (label {@code bucket}, ils ont leur chemin à eux,
 * borné au projet), et aucun secret vers le cluster d'un device (ADR 0025 « cluster externe »).</p>
 *
 * <h2>Lié à un projet et à une destination (revue de sécurité du 2026-10-02, points 2 et 3)</h2>
 * <p>Le droit de l'identité ne suffit pas : l'héritage d'un rôle de locataire (ou un joker) lui
 * ouvrirait tous les secrets. Un secret n'est remis que s'il porte aussi le label
 * {@code graal.systems/project} = le projet du job (même règle que les clés S3), et le label
 * {@value LowCodeCredentials#SECRET_HOST_LABEL} = la destination que la définition figée lui fait
 * ouvrir ({@code hôte:port} d'une base, {@code compte.blob.core.windows.net} pour Azure). Sans cela,
 * le DAG choisirait l'hôte — et y enverrait le mot de passe. Les deux labels sont immuables
 * ({@code SecretManager}).</p>
 *
 * <p>La définition lue est celle FIGÉE dans le run (c'est elle que l'init-container traduit),
 * à défaut celle du job. Le code généré lit {@code LOWCODE_SECRET_<ID>} ; la valeur entre dans le
 * Secret du run sous la même clé, lue par {@code secretKeyRef} ({@code job.yaml.ftl}).</p>
 */
@Slf4j
@Component
public class LowCodeSecrets {

    /** Au-delà, refus : un DAG n'a pas besoin de plus, et chacun coûte une décision RBAC. */
    static final int MAX_SECRETS = 16;

    private final SecretManagerInputPort secretManagerInputPort;
    private final RbacService rbacService;
    private final String issuers;
    /** Lot L07 : les connexions du projet, seules à ouvrir une destination SANS secret (HDFS, API publique). */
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
     * Les destinations sans secret du DAG ({@link LowCodeCredentials#connectorHosts}) que le projet
     * DÉCLARE par une connexion (même type, même hôte, même port) ; une destination non déclarée fait
     * refuser le run, en la nommant.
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
            // Le datanode d'un HDFS mono-nœud, sur l'hôte du namenode déclaré (vérifié ci-dessus).
            Set<String> opened = new java.util.LinkedHashSet<>(wanted);
            opened.addAll(LowCodeCredentials.hdfsDatanodeHosts(definition));
            return Mono.just(opened);
        });
    }

    /**
     * @param env   variable d'environnement → valeur en clair (Secret du run seulement)
     * @param hosts les destinations ({@code hôte:port}) de ces secrets, pour l'egress du run (et lui seul)
     */
    public record Resolved(Map<String, String> env, Set<String> hosts) {
        public static final Resolved NONE = new Resolved(Map.of(), Set.of());

        @Override
        public String toString() {
            return "Resolved[" + this.env.keySet() + " → " + this.hosts + "]";
        }
    }

    /** Les secrets du DAG et leurs destinations ; {@link Resolved#NONE} sans référence. */
    public Mono<Resolved> resolve(Tenant tenant, Job job, JobRun jobRun) {
        if (!(job.getOptions() instanceof LowCodeOptions options)) {
            return Mono.just(Resolved.NONE);
        }
        JsonNode definition = frozenOrCurrent(jobRun, options);
        Set<String> ids = LowCodeCredentials.secretIds(definition);
        Map<String, Set<String>> hosts = LowCodeCredentials.secretHosts(definition);
        if (ids.isEmpty()) {
            // Lot L07 : un DAG sans secret peut encore ouvrir des destinations déclarées par le projet.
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
     * Un secret de la plateforme pour l'identité du job, lié au projet du job et à la destination {@code host}
     * ({@code hôte:port}) — les MÊMES règles que pour un DAG : sert aussi au mot de passe de la connexion d'un job
     * Sqoop ({@link SqoopConnections}).
     */
    Mono<String> boundSecret(Tenant tenant, Job job, String id, String host) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), true);
    }

    /**
     * Comme {@link #boundSecret}, la valeur restant en base64 : pour une valeur BINAIRE, la keytab d'une connexion
     * {@code hdfs} kerbérisée ({@link KerberosConnections}), que le décodage en texte corromprait.
     */
    Mono<String> boundSecretData(Tenant tenant, Job job, String id, String host) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), false);
    }

    /**
     * ADR 0114, lot K2 (PR 3) : la clé d'une IDENTITÉ Kerberos du projet ({@code kerberos_identity_id}) pour le Secret du
     * run — keytab (base64) ou mot de passe (base64 de sa valeur), jamais décodée ici. Les règles d'une keytab du coffre
     * (ADR 0109), relues AU LANCEMENT et décidées par l'IDENTITÉ DU JOB, jamais par le lanceur ni par la créatrice de
     * l'identité (revue sécurité de #941, n° 1 : un éditeur sans {@code /secret/read} qui désigne l'identité d'une
     * autre ne lit pas sa keytab) :
     * <ul>
     *   <li>l'identité du job porte {@code /secret/read} sur le secret ;</li>
     *   <li>le secret porte {@code graal.systems/project} = le projet du job, le label de SA source
     *       ({@value LowCodeCredentials#SECRET_KEYTAB_LABEL} ou {@value LowCodeCredentials#SECRET_PASSWORD_LABEL}, jamais
     *       les deux) et {@value LowCodeCredentials#SECRET_REALM_LABEL} = le realm de l'identité (il remplace
     *       {@code lowcode-host}) ;</li>
     *   <li>ni secret de bucket, ni secret TENU ({@code HeldSecrets}).</li>
     * </ul>
     * Tout refus : le même 400 {@code LOWCODE_SECRET}, qui ne dit pas lequel des critères manque.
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

    /** Les labels d'une clé d'identité Kerberos : ce projet, CETTE source seule, CE realm. */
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
        return secret(tenant, job, identityId, id, hosts, true);
    }

    /**
     * Les connexions LIÉES à un job (ADR 0109, {@link ConnectionBindings}) : les mêmes règles, sans exception — l'IDENTITÉ
     * du job porte {@code /secret/read} sur le secret (y compris celui, créé par graal, de la connexion de la plateforme
     * d'un entrepôt géré : lire l'entrepôt ne suffit pas, revue du 2026-11-05), le secret porte les labels du projet et
     * de la destination, ce n'est ni un secret de bucket ni une keytab — et le refus que l'appelant nomme.
     */
    Mono<String> boundSecret(Tenant tenant, Job job, String id, String host, java.util.function.Supplier<RuntimeException> refusal) {
        return secret(tenant, job, job.getIdentityId(), id, host == null ? Set.of() : Set.of(host), true,
                Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ), refusal);
    }

    /**
     * {@link #boundSecret} d'une connexion {@code http} en mode OAuth (ADR 0112, revue du 2026-11-05) : le secret porte
     * EN PLUS le label {@value LowCodeCredentials#SECRET_API_HOST_LABEL} = {@code apiHost}, la destination du jeton.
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
                .map(secret -> LowCodeS3Credentials.decode(secret.getData()))
                .switchIfEmpty(Mono.error(refusal));
    }

    private Mono<String> secret(Tenant tenant, Job job, String identityId, String id, Set<String> hosts, boolean decode) {
        return secret(tenant, job, identityId, id, hosts, decode, Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ),
                () -> StandardErrorCodes.LOWCODE_SECRET.wrapAsException(
                        "No secret " + id + " is usable by the identity of job " + job.getId()
                                + ": it must grant this identity /secret/read, carry the label " + LowCodeCredentials.PROJECT_LABEL
                                + "=" + job.getProjectId() + " and the label " + LowCodeCredentials.SECRET_HOST_LABEL
                                + " of the destination the DAG opens with it"));
    }

    private Mono<String> secret(Tenant tenant, Job job, String identityId, String id, Set<String> hosts, boolean decode,
                                Scope grant, java.util.function.Supplier<RuntimeException> refusal) {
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
                // Une clé Kerberos (keytab, mot de passe d'identité : ADR 0114) ne part jamais en LOWCODE_SECRET_*, en
                // binding.* ni en mot de passe Sqoop ; le chemin binaire ne remet QUE des keytabs.
                .filter(secret -> decode ? !isKerberosKey(secret) : isKeytab(secret) && !isKerberosPassword(secret))
                .filter(secret -> boundTo(secret, job.getProjectId(), host))
                .flatMap(secret -> {
                    if (!decode) {
                        return Mono.just(secret.getData());
                    }
                    try {
                        return Mono.just(LowCodeS3Credentials.decode(secret.getData()));
                    } catch (IllegalArgumentException e) {
                        // La valeur d'un secret est le BASE64 de son contenu (POST /secrets, champ data) : une valeur posée
                        // en clair sortait en 500 « Illegal base64 character » au lancement du run (banc K0, 2026-11-24).
                        return Mono.error(StandardErrorCodes.LOWCODE_SECRET.wrapAsException("The value of secret " + id
                                + " is not base64 (the data of a secret is the base64 of its content): it cannot be handed to the run"));
                    }
                })
                .switchIfEmpty(refused);
    }

    /** Un secret de bucket a son propre chemin, borné au projet ({@link LowCodeS3Credentials}) : jamais par ici. */
    static boolean deliverable(Secret secret) {
        return secret.getData() != null
                && (secret.getLabels() == null || !secret.getLabels().containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL));
    }

    /**
     * Une keytab ({@value LowCodeCredentials#SECRET_KEYTAB_LABEL}) ne part que par {@link #boundSecretData}, vers
     * l'init-container {@code kinit} ; et ce chemin ne remet QUE des keytabs.
     */
    static boolean isKeytab(Secret secret) {
        return secret.getLabels() != null && "true".equals(secret.getLabels().get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
    }

    /** Le mot de passe d'une identité Kerberos ({@value LowCodeCredentials#SECRET_PASSWORD_LABEL}, ADR 0114 lot K2). */
    static boolean isKerberosPassword(Secret secret) {
        return secret.getLabels() != null && "true".equals(secret.getLabels().get(LowCodeCredentials.SECRET_PASSWORD_LABEL));
    }

    /**
     * Une clé Kerberos, keytab ou mot de passe : jamais remise comme un secret de DAG ({@code LOWCODE_SECRET_*}), d'une
     * liaison ({@code binding.*}) ni d'un mot de passe Sqoop, même si elle porte aussi {@code lowcode-host} (écart n° 3
     * de la PR des ressources K2) ; elle ne va qu'à l'init-container {@code kinit}.
     */
    static boolean isKerberosKey(Secret secret) {
        return isKeytab(secret) || isKerberosPassword(secret);
    }

    /** Le secret désigne CE projet et CETTE destination, par ses labels immuables. */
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
