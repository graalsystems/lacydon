// SPDX-License-Identifier: Apache-2.0
package graal.systems.app.bridge;

import graal.systems.ai.AiException;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.ai.port.RagInputPort;
import graal.systems.core.Tenant;
import graal.systems.system.domain.LaunchFailures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class WorkflowAiBridgeTest {

    @Test
    @DisplayName("a step shows why the gateway or the index refused: the budget, the model")
    void aRefusalIsShown() {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        LlmGatewayInputPort gateway = mock(LlmGatewayInputPort.class);
        when(gateway.complete(any(), any(), any()))
                .thenReturn(Mono.error(AiException.tooManyRequests("llm_quota_exceeded", "The budget of the project is used up", 60)));
        when(gateway.embed(any(), any(), any(), any()))
                .thenReturn(Mono.error(AiException.notFound("model_not_found", "The model 'large' does not exist")));
        RagInputPort rag = mock(RagInputPort.class);
        when(rag.findIndex(any(), any())).thenReturn(Mono.error(AiException.upstream("upstream_error", "The model server answered 500")));
        ObjectProvider<LlmGatewayInputPort> gateways = mock(ObjectProvider.class);
        when(gateways.getIfAvailable()).thenReturn(gateway);
        ObjectProvider<RagInputPort> indexes = mock(ObjectProvider.class);
        when(indexes.getIfAvailable()).thenReturn(rag);
        WorkflowAiBridge bridge = new WorkflowAiBridge(gateways, indexes);

        assertThat(shown(bridge.chat(tenant, "p", "w", Map.of()))).contains("The budget of the project is used up");
        assertThat(shown(bridge.embeddings(tenant, "p", "w", "large", List.of("text")))).contains("The model 'large' does not exist");
        assertThat(shown(bridge.retrieve(tenant, "p", "i", "question", 3))).contains("The model server answered 500");
    }

    private static String shown(Mono<?> call) {
        return LaunchFailures.message(catchThrowable(call::block));
    }
}
