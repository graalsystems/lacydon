package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import graal.systems.ai.AiException;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.adapter.LlmRepositoryAdapter;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Sans modèle de conversation de plateforme (ADR 0115), celui du locataire sert de défaut. */
class LlmGatewayDefaultModelTest {

    private static final String TENANT = "t";
    private final LlmRepositoryAdapter repository = mock(LlmRepositoryAdapter.class);
    private final LlmGatewayManager gateway = new LlmGatewayManager(repository, null, null, null,
            new AiSettings("http://embeddings/v1", "ollama", "", "", "nomic-embed-text", 1000, 512, 4096, Duration.ofSeconds(5)), null);

    private static LlmModel model(String name, String capability, boolean enabled) {
        return new LlmModel(name, TENANT, "p", name, "up-" + name, capability, null, enabled, Instant.EPOCH, Instant.EPOCH, false);
    }

    private void declare(LlmModel... models) {
        when(repository.findModels(TENANT)).thenReturn(Flux.just(models));
        for (LlmModel model : models) {
            when(repository.findModelByName(TENANT, model.name())).thenReturn(Mono.just(model));
        }
        when(repository.findProvider(TENANT, "p")).thenReturn(Mono.just(
                new LlmProvider("p", TENANT, "gw", "openai", "http://gw/v1", null, true, null, Instant.EPOCH, Instant.EPOCH, false)));
    }

    @Test
    void takesTheFirstEnabledChatModelOfTheTenant() {
        declare(model("zeta", LlmModel.CHAT, true), model("alpha", LlmModel.CHAT, false),
                model("beta", LlmModel.CHAT, true), model("aaa-embed", LlmModel.EMBEDDING, true));
        StepVerifier.create(gateway.resolve(TENANT, null, LlmModel.CHAT))
                .assertNext(resolved -> assertThat(resolved.model().name()).isEqualTo("beta"))
                .verifyComplete();
    }

    @Test
    void aNamedModelStaysTheCallersChoice() {
        declare(model("zeta", LlmModel.CHAT, true), model("beta", LlmModel.CHAT, true));
        StepVerifier.create(gateway.resolve(TENANT, "zeta", LlmModel.CHAT))
                .assertNext(resolved -> assertThat(resolved.model().name()).isEqualTo("zeta"))
                .verifyComplete();
    }

    @Test
    void withoutAnyChatModelTheRefusalIsNamed() {
        declare(model("aaa-embed", LlmModel.EMBEDDING, true));
        StepVerifier.create(gateway.resolve(TENANT, null, LlmModel.CHAT))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(AiException.class).hasMessageContaining("Name the model"))
                .verify();
    }
}
