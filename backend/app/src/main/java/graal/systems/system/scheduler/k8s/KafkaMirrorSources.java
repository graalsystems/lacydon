package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.ExternalKafkaOptions;
import graal.systems.system.Job;
import graal.systems.system.KafkaMirror;
import graal.systems.system.KafkaMirrorOptions;
import graal.systems.system.KafkaOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Stream;
import graal.systems.system.port.StreamManagerInputPort;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The model of a {@code kafka-mirror} run (ADR 0105, lot H10), at LAUNCH: the two streams re-read
 * (permissions checked when the job was written: read on the source, write on the target), the MirrorMaker 2
 * configuration as already validated {@code key=value} lines, the SASL clusters (mechanism, user, NAME of the
 * job secret that carries the password — the JAAS configuration is written by the run from its environment,
 * never here; the sealed password of an external stream is a tenant secret that the job can cite in {@code
 * secrets}), and the EXTERNAL brokers to open in the run's egress. Topics replicated under the same name
 * ({@code IdentityReplicationPolicy}): this is a migration.
 *
 * <p>A MANAGED stream does not enter these destinations: it lives in the execution namespace ({@code
 * <svc>.graal-run.svc}), which the connection rule rightly refuses ({@code RunConnections#namespaceRules}: 400
 * {@code RUN_CONNECTION_INVALID}, measured on dev on 2026-11-05), and it already has its own NetworkPolicies
 * — ingress from the runs of ITS tenant, egress from those runs to it ({@code
 * stream.network-policy-clients.yaml.ftl}, {@code KubernetesStreamSchedulerAdapter}).</p>
 */
@Component
public class KafkaMirrorSources {

    public static final String MODEL = "kafkaMirror";

    private final ObjectProvider<StreamManagerInputPort> streams;
    private final String issuers;

    public KafkaMirrorSources(ObjectProvider<StreamManagerInputPort> streams, @Value("${keycloak.issuers:}") String issuers) {
        this.streams = streams;
        this.issuers = issuers;
    }

    public Mono<Optional<Map<String, Object>>> model(Tenant tenant, Job job) {
        if (!(job.getOptions() instanceof KafkaMirrorOptions options)) {
            return Mono.just(Optional.empty());
        }
        StreamManagerInputPort port = this.streams == null ? null : this.streams.getIfAvailable();
        if (port == null) {
            return Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("No stream service: kafka-mirror cannot read its streams"));
        }
        return SystemAuthentications.runAsSystem(Mono.zip(stream(port, tenant, options.getSourceStreamId()),
                        stream(port, tenant, options.getTargetStreamId())), tenant.getId(), this.issuers)
                .map(t -> Optional.of(build(options, t.getT1(), t.getT2())));
    }

    private static Mono<Stream> stream(StreamManagerInputPort port, Tenant tenant, String id) {
        return port.findStreamById(tenant, id).switchIfEmpty(Mono.error(() -> StandardErrorCodes.RUN_CONNECTION_INVALID
                .wrapAsException("kafka-mirror: stream " + id + " not found in the tenant")));
    }

    static Map<String, Object> build(KafkaMirrorOptions options, Stream source, Stream target) {
        List<String> lines = new ArrayList<>(List.of("clusters=source, target",
                "source->target.enabled=true", "target->source.enabled=false",
                // `\` is an escape in a .properties file: doubled, the expression reaches MirrorMaker 2 intact.
                "source->target.topics=" + String.join("|", KafkaMirror.topics(options.getTopics())).replace("\\", "\\\\"),
                "replication.policy.class=org.apache.kafka.connect.mirror.IdentityReplicationPolicy",
                "sync.topic.acls.enabled=false", "emit.heartbeats.enabled=true", "emit.checkpoints.enabled=true",
                // a managed stream has ONE node: factor 1 for MirrorMaker 2's internal topics and those it creates.
                "replication.factor=1", "checkpoints.topic.replication.factor=1", "heartbeats.topic.replication.factor=1",
                "offset-syncs.topic.replication.factor=1", "offset.storage.replication.factor=1",
                "status.storage.replication.factor=1", "config.storage.replication.factor=1"));
        List<Map<String, Object>> sasl = new ArrayList<>();
        List<String> destinations = new ArrayList<>();
        cluster("source", source, options.getSourcePasswordEnv(), lines, sasl, destinations);
        cluster("target", target, options.getTargetPasswordEnv(), lines, sasl, destinations);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("lines", lines);
        model.put("sasl", sasl);
        model.put("destinations", destinations);
        model.put("durationSeconds", options.getDurationSeconds() == null ? KafkaMirror.DEFAULT_DURATION : options.getDurationSeconds());
        return model;
    }

    private static void cluster(String alias, Stream stream, String passwordEnv, List<String> lines,
                                List<Map<String, Object>> sasl, List<String> destinations) {
        List<String> brokers;
        String protocol = "PLAINTEXT";
        boolean managed = false;
        if (stream.getOptions() instanceof ExternalKafkaOptions external) {
            graal.systems.system.ExternalKafka.normalize(external);
            brokers = external.getBootstrapServers();
            protocol = external.getSecurityProtocol();
            if (protocol.startsWith("SASL_")) {
                if (StringUtils.isBlank(passwordEnv)) {
                    throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("kafka-mirror: stream " + stream.getId()
                            + " uses " + protocol + ": name the secret of the job holding its password (" + alias + "_password_env)");
                }
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("alias", alias);
                s.put("mechanism", external.getSaslMechanism());
                String username = StringUtils.defaultIfBlank(external.getSaslUsername(), StringUtils.trimToEmpty(stream.getUsername()));
                if (!username.matches("[A-Za-z0-9._@+=-]{1,256}")) {
                    throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("kafka-mirror: stream " + stream.getId()
                            + " uses " + protocol + " without a SASL user (sasl_username of its options, or username of the stream)");
                }
                s.put("username", username);
                s.put("passwordEnv", passwordEnv.strip());
                sasl.add(s);
                lines.add(alias + ".sasl.mechanism=" + external.getSaslMechanism());
            }
        } else if (stream.getOptions() instanceof KafkaOptions && StringUtils.isNotBlank(stream.getPublicUrl())
                && stream.getPublicUrl().matches("[a-z0-9.-]+:[0-9]{1,5}")) {
            brokers = List.of(stream.getPublicUrl());
            managed = true;
        } else {
            throw StandardErrorCodes.RUN_CONNECTION_INVALID.wrapAsException("kafka-mirror: stream " + stream.getId()
                    + " is neither an external Kafka (external-kafka options) nor a running managed Kafka");
        }
        lines.add(alias + ".bootstrap.servers=" + String.join(",", brokers));
        lines.add(alias + ".security.protocol=" + protocol);
        if (!managed) {
            destinations.addAll(brokers);
        }
    }

    /** The brokers to open in the run's egress ({@code host:port}), empty for another job. */
    @SuppressWarnings("unchecked")
    static List<String> destinations(Map<String, Object> root) {
        return root.get(MODEL) instanceof Map<?, ?> m && m.get("destinations") instanceof List<?> l ? (List<String>) l : List.of();
    }
}
