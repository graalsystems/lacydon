package graal.systems.ai.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.LlmBudget;
import graal.systems.ai.LlmConsumption;
import graal.systems.ai.LlmKey;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.LlmUsage;
import graal.systems.ai.port.LlmAdminInputPort;

import java.util.LinkedHashMap;
import java.util.Map;

import static graal.systems.ai.api.AiResponses.iso;

/**
 * Le format de fil des ressources de la passerelle : snake_case, comme le contrat ({@code merged.yaml},
 * schémas {@code LlmProvider}, {@code LlmModel}, {@code LlmKey}, {@code LlmBudget}, {@code LlmUsage}).
 * Une clé d'amont n'en sort jamais (seulement {@code has_api_key}) ; une clé de projet n'en sort qu'à sa
 * création ({@link #createdKey}).
 */
final class AiViews {

    private AiViews() {
    }

    static Map<String, Object> provider(LlmProvider p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.id());
        out.put("name", p.name());
        out.put("kind", p.kind());
        out.put("base_url", p.baseUrl());
        out.put("has_api_key", p.apiKey() != null && !p.apiKey().isBlank());
        out.put("enabled", p.enabled());
        out.put("description", p.description());
        out.put("platform", p.platform());
        out.put("created", iso(p.created()));
        out.put("updated", iso(p.updated()));
        return out;
    }

    static Map<String, Object> model(LlmModel m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", m.id());
        out.put("name", m.name());
        out.put("provider_id", m.providerId());
        out.put("upstream_model", m.upstreamModel());
        out.put("capability", m.capability());
        out.put("context_window", m.contextWindow());
        out.put("enabled", m.enabled());
        out.put("platform", m.platform());
        out.put("created", iso(m.created()));
        out.put("updated", iso(m.updated()));
        return out;
    }

    static Map<String, Object> key(LlmKey k) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", k.id());
        out.put("project_id", k.projectId());
        out.put("name", k.name());
        out.put("prefix", "gk1." + k.tenantId() + "." + k.id());
        out.put("last_four", k.lastFour());
        out.put("created_by", k.createdBy());
        out.put("created", iso(k.created()));
        out.put("expires", iso(k.expires()));
        out.put("revoked", iso(k.revoked()));
        out.put("last_used", iso(k.lastUsed()));
        return out;
    }

    static Map<String, Object> createdKey(LlmAdminInputPort.CreatedKey created) {
        Map<String, Object> out = key(created.key());
        out.put("key", created.token());
        return out;
    }

    static Map<String, Object> budget(LlmBudget b) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project_id", b.projectId());
        out.put("period", b.period());
        out.put("token_limit", b.tokenLimit());
        out.put("pii_masking", b.piiMasking());
        out.put("updated", iso(b.updated()));
        return out;
    }

    static Map<String, Object> budgetView(LlmAdminInputPort.BudgetView view) {
        Map<String, Object> out = budget(view.budget());
        out.put("platform_default", view.platformDefault());
        LlmConsumption c = view.consumption();
        Map<String, Object> consumption = new LinkedHashMap<>();
        consumption.put("window_start", iso(c.windowStart()));
        consumption.put("window_end", iso(c.windowEnd()));
        consumption.put("used", c.used());
        consumption.put("reserved", c.reserved());
        consumption.put("remaining", Math.max(0, c.tokenLimit() - c.used() - c.reserved()));
        out.put("consumption", consumption);
        return out;
    }

    static Map<String, Object> usage(LlmUsage u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.id());
        out.put("project_id", u.projectId());
        out.put("key_id", u.keyId());
        out.put("principal_type", u.principalType());
        out.put("principal_id", u.principalId());
        out.put("model", u.model());
        out.put("operation", u.operation());
        out.put("prompt_tokens", u.promptTokens());
        out.put("completion_tokens", u.completionTokens());
        out.put("total_tokens", u.totalTokens());
        out.put("latency_ms", u.latencyMs());
        out.put("status", u.status());
        out.put("error_code", u.errorCode());
        out.put("pii_masked", u.piiMasked());
        out.put("created", iso(u.created()));
        return out;
    }
}
