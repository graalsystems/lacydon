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
 * A model exposed by the gateway under an ALIAS ({@link #name()}, what the caller puts in
 * {@code model}), served by a provider under its upstream name ({@link #upstreamModel()}).
 *
 * @param capability {@link #CHAT} or {@link #EMBEDDING}
 */
public record LlmModel(String id, String tenantId, String providerId, String name, String upstreamModel,
                       String capability, Integer contextWindow, boolean enabled, Instant created, Instant updated,
                       boolean platform) {

    public static final String CHAT = "chat";
    public static final String EMBEDDING = "embedding";
}
