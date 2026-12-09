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
 * Le pont vers le registre des jetons à usage unique de {@code system} ({@code s_system.single_use}),
 * pour le domaine <strong>support</strong> : un défi ALTCHA de ticket n'est accepté qu'une fois, toutes
 * répliques confondues (SEC-8, 2026-10-06). Même mécanisme que le ticket d'ouverture d'un espace de
 * travail (ADR 0028) : insertion conditionnelle sur la clé primaire, la première réplique gagne.
 */
@Configuration(proxyBeanMethods = false)
public class SupportBridges {

    /** Le {@code purpose} des défis ALTCHA dans {@code s_system.single_use} (≤ 32 caractères). */
    static final String PURPOSE = "altcha-ticket";

    @Bean
    public ChallengeReplayAdapter supportChallengeReplayBridge(SingleUseRepositoryAdapter singleUse) {
        return (challenge, expiresAt, now) -> singleUse.claim(PURPOSE, challenge, expiresAt, now);
    }
}
