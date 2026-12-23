package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The gateway settings (prefix {@code graal.ai}, variables {@code GRAAL_AI_*}:
 * {@code application.yml}).
 *
 * <h2>The platform provider</h2>
 * <p>{@code graal.ai.platform-provider.url} designates the model server that the chart deploys
 * ({@code llm} component, ADR 0080 §3). It serves ALL tenants, under the reserved identifier
 * {@value LlmProvider#PLATFORM_ID}, without a row in the database. Empty: no platform provider, and
 * only the providers declared by a tenant answer.</p>
 */
@Component
public class AiSettings {

    private final String platformUrl;
    private final String platformKind;
    private final String platformApiKey;
    private final List<String> platformChatModels;
    private final List<String> platformEmbeddingModels;
    private final long defaultDailyTokenLimit;
    private final int defaultMaxTokens;
    private final int maxCompletionTokens;
    private final Duration upstreamTimeout;

    public AiSettings(
            @Value("${graal.ai.platform-provider.url:}") String platformUrl,
            @Value("${graal.ai.platform-provider.kind:ollama}") String platformKind,
            @Value("${graal.ai.platform-provider.api-key:}") String platformApiKey,
            @Value("${graal.ai.platform-provider.chat-models:}") String platformChatModels,
            @Value("${graal.ai.platform-provider.embedding-models:nomic-embed-text}") String platformEmbeddingModels,
            @Value("${graal.ai.default-daily-token-limit:200000}") long defaultDailyTokenLimit,
            @Value("${graal.ai.default-max-tokens:512}") int defaultMaxTokens,
            @Value("${graal.ai.max-completion-tokens:4096}") int maxCompletionTokens,
            @Value("${graal.ai.upstream-timeout:PT180S}") Duration upstreamTimeout) {
        this.platformUrl = StringUtils.trimToEmpty(platformUrl);
        this.platformKind = StringUtils.defaultIfBlank(platformKind, "ollama");
        this.platformApiKey = StringUtils.trimToNull(platformApiKey);
        this.platformChatModels = split(platformChatModels);
        this.platformEmbeddingModels = split(platformEmbeddingModels);
        this.defaultDailyTokenLimit = Math.max(0, defaultDailyTokenLimit);
        this.defaultMaxTokens = Math.max(1, defaultMaxTokens);
        this.maxCompletionTokens = Math.max(this.defaultMaxTokens, maxCompletionTokens);
        this.upstreamTimeout = upstreamTimeout == null ? Duration.ofSeconds(180) : upstreamTimeout;
    }

    static List<String> split(String list) {
        if (StringUtils.isBlank(list)) {
            return List.of();
        }
        return Arrays.stream(list.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }

    /** The platform provider, if configured. */
    public Optional<LlmProvider> platformProvider() {
        if (this.platformUrl.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new LlmProvider(LlmProvider.PLATFORM_ID, null, "graal (platform)", this.platformKind,
                this.platformUrl, null, true, "The model server deployed with graal (llm component)", Instant.EPOCH,
                Instant.EPOCH, true));
    }

    /** The key of the platform upstream, in clear text (environment variable), or {@code null}. */
    public String platformApiKey() {
        return this.platformApiKey;
    }

    /** The platform models, exposed under their upstream names. */
    public List<LlmModel> platformModels() {
        if (this.platformUrl.isEmpty()) {
            return List.of();
        }
        List<LlmModel> models = new ArrayList<>();
        for (String name : this.platformChatModels) {
            models.add(new LlmModel("platform:" + name, null, LlmProvider.PLATFORM_ID, name, name, LlmModel.CHAT, null,
                    true, Instant.EPOCH, Instant.EPOCH, true));
        }
        for (String name : this.platformEmbeddingModels) {
            models.add(new LlmModel("platform:" + name, null, LlmProvider.PLATFORM_ID, name, name, LlmModel.EMBEDDING,
                    null, true, Instant.EPOCH, Instant.EPOCH, true));
        }
        return models;
    }

    /** The platform model taken when the caller does not name one, for this capability. */
    public Optional<String> defaultModel(String capability) {
        List<String> names = LlmModel.EMBEDDING.equals(capability) ? this.platformEmbeddingModels : this.platformChatModels;
        return this.platformUrl.isEmpty() || names.isEmpty() ? Optional.empty() : Optional.of(names.getFirst());
    }

    public long defaultDailyTokenLimit() {
        return this.defaultDailyTokenLimit;
    }

    public int defaultMaxTokens() {
        return this.defaultMaxTokens;
    }

    public int maxCompletionTokens() {
        return this.maxCompletionTokens;
    }

    public Duration upstreamTimeout() {
        return this.upstreamTimeout;
    }
}
