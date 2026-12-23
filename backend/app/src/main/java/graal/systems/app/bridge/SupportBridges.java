package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.support.adapter.ChallengeReplayAdapter;
import graal.systems.system.adapter.SingleUseRepositoryAdapter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The bridge to the single-use token registry of {@code system} ({@code s_system.single_use}),
 * for the <strong>support</strong> domain: a ticket's ALTCHA challenge is accepted only once, across all
 * replicas (SEC-8, 2026-10-06). Same mechanism as the opening ticket of a workspace
 * (ADR 0028): conditional insert on the primary key, the first replica wins.
 */
@Configuration(proxyBeanMethods = false)
public class SupportBridges {

    /** The {@code purpose} of ALTCHA challenges in {@code s_system.single_use} (≤ 32 characters). */
    static final String PURPOSE = "altcha-ticket";

    @Bean
    public ChallengeReplayAdapter supportChallengeReplayBridge(SingleUseRepositoryAdapter singleUse) {
        return (challenge, expiresAt, now) -> singleUse.claim(PURPOSE, challenge, expiresAt, now);
    }
}
