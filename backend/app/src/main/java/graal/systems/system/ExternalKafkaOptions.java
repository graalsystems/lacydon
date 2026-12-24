package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * An attached EXTERNAL Kafka (ADR 0105, lot H10): the concrete subtype of {@link ExternalStreamOptions} that was
 * missing. No secret value here: the SASL password is a secret of the job that reads this stream ({@code
 * kafka-mirror}:
 * {@code source_password_env} / {@code target_password_env}), exposed as an environment variable by the run's
 * Secret.
 */
@Getter
@Setter
public class ExternalKafkaOptions extends ExternalStreamOptions {
    /** The brokers, {@code host:port}; all those that clients will reach (the run's egress opens only them). */
    private List<String> bootstrapServers;
    /** {@code PLAINTEXT}, {@code SSL}, {@code SASL_PLAINTEXT} ou {@code SASL_SSL}. */
    private String securityProtocol;
    /** {@code PLAIN}, {@code SCRAM-SHA-256} or {@code SCRAM-SHA-512} (SASL only). */
    private String saslMechanism;
    /** The SASL user (not a secret). */
    private String saslUsername;
}
