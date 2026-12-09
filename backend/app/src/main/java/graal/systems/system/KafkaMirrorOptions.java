package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.List;

/**
 * Le type {@code kafka-mirror} (ADR 0105, lot H10) : MirrorMaker 2 en mode dédié dans l'image {@code kafka}, d'un flux
 * Kafka (externe ou géré) vers un autre, pendant {@code duration_seconds}. Les mots de passe SASL sont des secrets DU JOB
 * ({@code secrets}), nommés ici et lus dans l'environnement du run — comme {@code password_env} de Sqoop.
 */
@Data
public class KafkaMirrorOptions extends Options {
    private String sourceStreamId;
    private String targetStreamId;
    /** Les sujets répliqués : des expressions régulières de noms de sujets (liste blanche de MirrorMaker 2). */
    private List<String> topics;
    private String sourcePasswordEnv;
    private String targetPasswordEnv;
    /** La fenêtre de réplication (défaut 3600 s, 7 jours au plus) : à son terme, le run se termine en succès. */
    private Integer durationSeconds;
}
