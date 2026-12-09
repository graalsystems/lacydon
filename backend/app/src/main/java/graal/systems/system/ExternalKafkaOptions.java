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
 * Un Kafka EXTERNE raccordé (ADR 0105, lot H10) : le sous-type concret d'{@link ExternalStreamOptions} qui manquait.
 * Aucune valeur secrète ici : le mot de passe SASL est un secret du job qui lit ce flux ({@code kafka-mirror} :
 * {@code source_password_env} / {@code target_password_env}), exposé en variable d'environnement par le Secret du run.
 */
@Getter
@Setter
public class ExternalKafkaOptions extends ExternalStreamOptions {
    /** Les brokers, {@code hôte:port} ; tous ceux que les clients joindront (l'egress du run n'ouvre qu'eux). */
    private List<String> bootstrapServers;
    /** {@code PLAINTEXT}, {@code SSL}, {@code SASL_PLAINTEXT} ou {@code SASL_SSL}. */
    private String securityProtocol;
    /** {@code PLAIN}, {@code SCRAM-SHA-256} ou {@code SCRAM-SHA-512} (SASL seulement). */
    private String saslMechanism;
    /** L'utilisateur SASL (pas un secret). */
    private String saslUsername;
}
