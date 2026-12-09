// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import lombok.Data;

import java.util.Set;

/**
 * A call to an AI agent (ADR 0102) : the LLM gateway, or an agent speaking the Agent2Agent protocol.
 *
 * <p>The providers are frozen to {@link #PROVIDERS} (2026-11-12, ADR 0102 §7) : a provider is a public protocol,
 * never the private API of another product. Any other value is refused when the workflow is written, when a run
 * starts, and by the executor itself — named, never routed to {@code llm}.</p>
 */
@Data
public class AgentTask extends Task {
    public static final String LLM = "llm";
    public static final String A2A = "a2a";
    /** The only providers of the step (ADR 0102 §7) ; {@code AgentProvidersTest} freezes this set. */
    public static final Set<String> PROVIDERS = Set.of(LLM, A2A);

    private String provider;
    private String prompt;
    private String system;
    private String model;
    private String ragIndexId;
    private String outputFormat;
    private Double temperature;
    private Integer maxTokens;
    private String connectionId;
    private String path;
    private Integer pollIntervalSeconds;
}
