package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * <strong>ai</strong> module — the sovereign LLM gateway, RAG, the assistants, agent governance
 * (ADR 0080). Same rule as the other five: one configuration imported per flag
 * {@code graal.ai.<module>.enabled}, true by default; when off, what depends on it answers
 * <strong>501 {@code feature_disabled}</strong> ({@code DisabledModulePorts}, contract fallback).
 */
@Configuration(proxyBeanMethods = false)
@Import({
        IntelligenceModule.AiDomain.class,
        IntelligenceModule.AiStorage.class,
        IntelligenceModule.AiUpstream.class,
        IntelligenceModule.AiRestApi.class
})
public class IntelligenceModule {

    /** ai/domain — graal.systems.ai.domain.AiDomainConfiguration — flag graal.ai.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.domain.enabled")
    @Import(graal.systems.ai.domain.AiDomainConfiguration.class)
    public static class AiDomain {
    }

    /** ai/jdbc — graal.systems.ai.jdbc.AiStorageConfiguration — flag graal.ai.jdbc-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.jdbc-storage.enabled")
    @Import(graal.systems.ai.jdbc.AiStorageConfiguration.class)
    public static class AiStorage {
    }

    /** ai/upstream — graal.systems.ai.upstream.AiUpstreamConfiguration — flag graal.ai.upstream.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.upstream.enabled")
    @Import(graal.systems.ai.upstream.AiUpstreamConfiguration.class)
    public static class AiUpstream {
    }

    /** ai/api — graal.systems.ai.api.AiRestApiConfiguration — flag graal.ai.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.ai.rest-api.enabled")
    @Import(graal.systems.ai.api.AiRestApiConfiguration.class)
    public static class AiRestApi {
    }
}
