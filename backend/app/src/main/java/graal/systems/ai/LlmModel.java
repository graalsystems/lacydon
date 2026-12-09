package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Un modèle exposé par la passerelle sous un ALIAS ({@link #name()}, ce que l'appelant met dans
 * {@code model}), servi par un fournisseur sous son nom amont ({@link #upstreamModel()}).
 *
 * @param capability {@link #CHAT} ou {@link #EMBEDDING}
 */
public record LlmModel(String id, String tenantId, String providerId, String name, String upstreamModel,
                       String capability, Integer contextWindow, boolean enabled, Instant created, Instant updated,
                       boolean platform) {

    public static final String CHAT = "chat";
    public static final String EMBEDDING = "embedding";
}
