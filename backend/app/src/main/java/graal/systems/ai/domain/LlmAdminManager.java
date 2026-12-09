package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.LlmBudget;
import graal.systems.ai.LlmKey;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.LlmUsage;
import graal.systems.ai.adapter.LlmRepositoryAdapter;
import graal.systems.ai.adapter.LlmUpstreamAdapter;
import graal.systems.ai.port.LlmAdminInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * L'administration de la passerelle (F7.6). Les droits passent TOUJOURS avant la validation du corps
 * et avant la lecture de la ressource ({@code RightBeforeValidationTest}) :
 *
 * <ul>
 *   <li>fournisseurs, modèles, budgets : {@value #ADMIN} sur le locataire (Tenant Administrator,
 *       Tenant Privileged) ;</li>
 *   <li>clés d'un projet : {@value #ADMIN} sur le projet (Project Owner) ou le locataire ; une clé que
 *       l'appelant ne peut pas gérer est ABSENTE (404), jamais « interdite » ;</li>
 *   <li>budget et journal d'un projet : {@value #READ} sur le projet, ou {@value #ADMIN}.</li>
 * </ul>
 */
@Service
public class LlmAdminManager implements LlmAdminInputPort {

    public static final String ADMIN = "/llm/admin";
    public static final String READ = "/llm/read";

    static final Set<String> KINDS = Set.of("openai", "ollama", "vllm", "llamacpp", "tgi");
    static final Pattern MODEL_NAME = Pattern.compile("[A-Za-z0-9._:/-]{1,128}");

    private final LlmRepositoryAdapter repository;
    private final LlmUpstreamAdapter upstream;
    private final RbacService rbac;
    private final TenantSecretStore secrets;
    private final AiSettings settings;
    private final LlmGatewayManager gateway;
    private Clock clock = Clock.systemUTC();

    public LlmAdminManager(LlmRepositoryAdapter repository, LlmUpstreamAdapter upstream, RbacService rbac,
                           TenantSecretStore secrets, AiSettings settings, LlmGatewayManager gateway) {
        this.repository = repository;
        this.upstream = upstream;
        this.rbac = rbac;
        this.secrets = secrets;
        this.settings = settings;
        this.gateway = gateway;
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    /** La clé du coffre sous laquelle est scellée la clé d'amont d'un fournisseur (donnée associée AES-GCM). */
    static String providerKeyName(String providerId) {
        return "llm-provider:" + providerId + ":api_key";
    }

    private <T> Mono<T> asTenantAdmin(Tenant tenant, Mono<T> work) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN), work);
    }

    private <T> Flux<T> asTenantAdmin(Tenant tenant, Flux<T> work) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN), work);
    }

    // --- fournisseurs ----------------------------------------------------------------------------

    @Override
    public Flux<LlmProvider> findProviders(Tenant tenant) {
        return asTenantAdmin(tenant, Flux.defer(() -> Flux.concat(
                Mono.justOrEmpty(this.settings.platformProvider()),
                this.repository.findProviders(tenant.getId()))));
    }

    @Override
    public Mono<LlmProvider> findProvider(Tenant tenant, String id) {
        return asTenantAdmin(tenant, Mono.defer(() -> providerOf(tenant, id)));
    }

    private Mono<LlmProvider> providerOf(Tenant tenant, String id) {
        if (LlmProvider.PLATFORM_ID.equals(id)) {
            return Mono.justOrEmpty(this.settings.platformProvider())
                    .switchIfEmpty(Mono.error(() -> AiException.notFound("PROVIDER_NOT_FOUND", "Provider " + id + " does not exist")));
        }
        return this.repository.findProvider(tenant.getId(), id)
                .switchIfEmpty(Mono.error(() -> AiException.notFound("PROVIDER_NOT_FOUND", "Provider " + id + " does not exist")));
    }

    @Override
    public Mono<LlmProvider> createProvider(Tenant tenant, Map<String, Object> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            String id = UUID.randomUUID().toString();
            Instant now = this.clock.instant();
            String name = requiredText(body, "name", 128);
            String kind = kindOf(body.get("kind"), "openai");
            String baseUrl = baseUrl(requiredText(body, "base_url", 1024));
            String apiKey = optionalText(body, "api_key", 4096);
            LlmProvider provider = new LlmProvider(id, tenant.getId(), name, kind, baseUrl,
                    apiKey == null ? null : this.secrets.seal(tenant, providerKeyName(id), apiKey),
                    bool(body, "enabled", true), optionalText(body, "description", 2000), now, now, false);
            return this.repository.createProvider(provider);
        }));
    }

    @Override
    public Mono<LlmProvider> updateProvider(Tenant tenant, String id, Map<String, Object> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            if (LlmProvider.PLATFORM_ID.equals(id)) {
                return Mono.error(AiException.badRequest("PROVIDER_READ_ONLY", "The platform provider is configured by the operator"));
            }
            return providerOf(tenant, id).flatMap(current -> {
                String name = body.containsKey("name") ? requiredText(body, "name", 128) : current.name();
                String kind = body.containsKey("kind") ? kindOf(body.get("kind"), current.kind()) : current.kind();
                String baseUrl = body.containsKey("base_url") ? baseUrl(requiredText(body, "base_url", 1024)) : current.baseUrl();
                String apiKey = current.apiKey();
                if (body.containsKey("api_key")) {
                    String plain = optionalText(body, "api_key", 4096);
                    apiKey = plain == null ? null : this.secrets.seal(tenant, providerKeyName(id), plain);
                }
                String description = body.containsKey("description") ? optionalText(body, "description", 2000) : current.description();
                LlmProvider updated = new LlmProvider(id, tenant.getId(), name, kind, baseUrl, apiKey,
                        bool(body, "enabled", current.enabled()), description, current.created(), this.clock.instant(), false);
                return this.repository.updateProvider(updated);
            });
        }));
    }

    @Override
    public Mono<Void> deleteProvider(Tenant tenant, String id) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            if (LlmProvider.PLATFORM_ID.equals(id)) {
                return Mono.error(AiException.badRequest("PROVIDER_READ_ONLY", "The platform provider is configured by the operator"));
            }
            return this.repository.deleteProvider(tenant.getId(), id).flatMap(deleted -> deleted
                    ? Mono.<Void>empty()
                    : Mono.error(AiException.notFound("PROVIDER_NOT_FOUND", "Provider " + id + " does not exist")));
        }));
    }

    @Override
    public Mono<ProviderCheck> checkProvider(Tenant tenant, String id) {
        return asTenantAdmin(tenant, Mono.defer(() -> providerOf(tenant, id).flatMap(provider -> {
            String key = provider.platform() ? this.settings.platformApiKey() : this.gateway.openKey(tenant.getId(), provider);
            return this.upstream.models(provider, key)
                    .map(models -> new ProviderCheck(true, models, null))
                    .onErrorResume(e -> Mono.just(new ProviderCheck(false, List.of(), e.getMessage())));
        })));
    }

    // --- modèles ---------------------------------------------------------------------------------

    @Override
    public Flux<LlmModel> findModels(Tenant tenant) {
        return asTenantAdmin(tenant, Flux.defer(() -> Flux.concat(
                this.repository.findModels(tenant.getId()),
                Flux.fromIterable(this.settings.platformModels()))));
    }

    @Override
    public Mono<LlmModel> findModel(Tenant tenant, String id) {
        return asTenantAdmin(tenant, Mono.defer(() -> modelOf(tenant, id)));
    }

    private Mono<LlmModel> modelOf(Tenant tenant, String id) {
        return this.repository.findModel(tenant.getId(), id)
                .switchIfEmpty(Mono.defer(() -> Mono.justOrEmpty(this.settings.platformModels().stream()
                        .filter(m -> m.id().equals(id)).findFirst())))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("MODEL_NOT_FOUND", "Model " + id + " does not exist")));
    }

    @Override
    public Mono<LlmModel> createModel(Tenant tenant, Map<String, Object> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            String name = modelName(requiredText(body, "name", 128));
            String providerId = requiredText(body, "provider_id", 64);
            String upstreamModel = requiredText(body, "upstream_model", 256);
            String capability = capabilityOf(body.get("capability"), LlmModel.CHAT);
            Integer contextWindow = optionalInt(body, "context_window", 1, 10_000_000);
            Instant now = this.clock.instant();
            LlmModel model = new LlmModel(UUID.randomUUID().toString(), tenant.getId(), providerId, name, upstreamModel,
                    capability, contextWindow, bool(body, "enabled", true), now, now, false);
            return providerOf(tenant, providerId)
                    .onErrorMap(AiException.class, e -> AiException.badRequest("PROVIDER_NOT_FOUND", e.getMessage()))
                    .then(this.repository.createModel(model));
        }));
    }

    @Override
    public Mono<LlmModel> updateModel(Tenant tenant, String id, Map<String, Object> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findModel(tenant.getId(), id)
                .switchIfEmpty(Mono.error(() -> id.startsWith("platform:")
                        ? AiException.badRequest("MODEL_READ_ONLY", "A platform model is configured by the operator")
                        : AiException.notFound("MODEL_NOT_FOUND", "Model " + id + " does not exist")))
                .flatMap(current -> {
                    String providerId = body.containsKey("provider_id") ? requiredText(body, "provider_id", 64) : current.providerId();
                    LlmModel updated = new LlmModel(id, tenant.getId(), providerId,
                            body.containsKey("name") ? modelName(requiredText(body, "name", 128)) : current.name(),
                            body.containsKey("upstream_model") ? requiredText(body, "upstream_model", 256) : current.upstreamModel(),
                            body.containsKey("capability") ? capabilityOf(body.get("capability"), current.capability()) : current.capability(),
                            body.containsKey("context_window") ? optionalInt(body, "context_window", 1, 10_000_000) : current.contextWindow(),
                            bool(body, "enabled", current.enabled()), current.created(), this.clock.instant(), false);
                    return providerOf(tenant, providerId)
                            .onErrorMap(AiException.class, e -> AiException.badRequest("PROVIDER_NOT_FOUND", e.getMessage()))
                            .then(this.repository.updateModel(updated));
                })));
    }

    @Override
    public Mono<Void> deleteModel(Tenant tenant, String id) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.deleteModel(tenant.getId(), id).flatMap(deleted -> deleted
                ? Mono.<Void>empty()
                : Mono.error(AiException.notFound("MODEL_NOT_FOUND", "Model " + id + " does not exist")))));
    }

    // --- clés ------------------------------------------------------------------------------------

    private Mono<Boolean> canManageKeys(Tenant tenant, String projectId) {
        return this.rbac.hasAnyPermissions(tenant, List.of(
                Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                Scope.of("project", projectId, ADMIN)));
    }

    @Override
    public Flux<LlmKey> findKeys(Tenant tenant, String projectId) {
        if (StringUtils.isBlank(projectId)) {
            return asTenantAdmin(tenant, Flux.defer(() -> this.repository.findKeys(tenant.getId(), null)));
        }
        return this.rbac.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                        Scope.of("project", projectId, ADMIN)),
                Flux.defer(() -> this.repository.findKeys(tenant.getId(), projectId)));
    }

    @Override
    public Mono<CreatedKey> createKey(Tenant tenant, Map<String, Object> body) {
        Object rawProject = body == null ? null : body.get("project_id");
        String projectId = rawProject instanceof String s && !s.isBlank() ? s : null;
        Scope scope = projectId == null
                ? Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN)
                : Scope.of("project", projectId, ADMIN);
        return this.rbac.doIfAnyPermissions(tenant, List.of(Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN), scope), Mono.defer(() -> {
            if (projectId == null) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "project_id is mandatory"));
            }
            String name = optionalText(body, "name", 128);
            Integer days = optionalInt(body, "expires_in_days", 1, 3650);
            return this.repository.projectExists(tenant.getId(), projectId).flatMap(exists -> {
                if (!exists) {
                    return Mono.error(AiException.badRequest("PROJECT_NOT_FOUND", "Project " + projectId + " does not exist"));
                }
                return AiCallers.current().flatMap(auth -> {
                    Instant now = this.clock.instant();
                    LlmKeys.Generated generated = LlmKeys.generate(tenant.getId());
                    LlmKey key = new LlmKey(generated.keyId(), tenant.getId(), projectId,
                            name == null ? "clé " + generated.lastFour() : name, generated.secretHash(), generated.lastFour(),
                            AiCallers.principalId(auth), now, days == null ? null : now.plus(Duration.ofDays(days)), null, null);
                    return this.repository.createKey(key).map(saved -> new CreatedKey(saved, generated.token()));
                });
            });
        }));
    }

    @Override
    public Mono<Void> revokeKey(Tenant tenant, String id) {
        return this.repository.findKey(tenant.getId(), id)
                .filterWhen(key -> canManageKeys(tenant, key.projectId()))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("KEY_NOT_FOUND", "Key " + id + " does not exist")))
                .flatMap(key -> this.repository.revokeKey(tenant.getId(), id, this.clock.instant()))
                .then();
    }

    // --- budgets ---------------------------------------------------------------------------------

    @Override
    public Flux<LlmBudget> findBudgets(Tenant tenant) {
        return asTenantAdmin(tenant, Flux.defer(() -> this.repository.findBudgets(tenant.getId())));
    }

    @Override
    public Mono<BudgetView> findBudget(Tenant tenant, String projectId) {
        return this.rbac.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                        Scope.of("project", projectId, ADMIN),
                        Scope.of("project", projectId, READ)),
                Mono.defer(() -> view(tenant, projectId)));
    }

    private Mono<BudgetView> view(Tenant tenant, String projectId) {
        return this.repository.projectExists(tenant.getId(), projectId).flatMap(exists -> {
            if (!exists) {
                return Mono.error(AiException.notFound("PROJECT_NOT_FOUND", "Project " + projectId + " does not exist"));
            }
            return this.repository.findBudget(tenant.getId(), projectId)
                    .map(b -> new Object[]{b, false})
                    .defaultIfEmpty(new Object[]{this.gateway.defaultBudget(tenant.getId(), projectId), true})
                    .flatMap(pair -> {
                        LlmBudget budget = (LlmBudget) pair[0];
                        Instant[] window = LlmGatewayManager.window(budget.period(), this.clock.instant());
                        return this.repository.consumption(tenant.getId(), projectId, budget.period(), window[0], window[1], budget.tokenLimit())
                                .map(c -> new BudgetView(budget, (Boolean) pair[1], c));
                    });
        });
    }

    @Override
    public Mono<BudgetView> saveBudget(Tenant tenant, String projectId, Map<String, Object> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            Object rawLimit = body.get("token_limit");
            if (!(rawLimit instanceof Number number) || number.longValue() < 0) {
                return Mono.error(AiException.badRequest("BUDGET_INVALID", "token_limit must be a non-negative integer"));
            }
            String period = body.get("period") == null ? LlmBudget.DAY : String.valueOf(body.get("period")).toLowerCase(Locale.ROOT);
            if (!LlmBudget.DAY.equals(period) && !LlmBudget.MONTH.equals(period)) {
                return Mono.error(AiException.badRequest("BUDGET_INVALID", "period must be day or month"));
            }
            boolean masking = bool(body, "pii_masking", true);
            return this.repository.projectExists(tenant.getId(), projectId).flatMap(exists -> exists
                    ? this.repository.saveBudget(new LlmBudget(tenant.getId(), projectId, period, number.longValue(), masking, this.clock.instant()))
                            .then(view(tenant, projectId))
                    : Mono.error(AiException.notFound("PROJECT_NOT_FOUND", "Project " + projectId + " does not exist")));
        }));
    }

    @Override
    public Mono<Void> deleteBudget(Tenant tenant, String projectId) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.deleteBudget(tenant.getId(), projectId).flatMap(deleted -> deleted
                ? Mono.<Void>empty()
                : Mono.error(AiException.notFound("BUDGET_NOT_FOUND", "Project " + projectId + " has no budget of its own")))));
    }

    // --- journal d'usage -------------------------------------------------------------------------

    @Override
    public Flux<LlmUsage> findUsages(Tenant tenant, String projectId, Instant since, int limit) {
        int bounded = Math.max(1, Math.min(limit, 1000));
        Instant from = since == null ? this.clock.instant().minus(Duration.ofDays(30)) : since;
        if (StringUtils.isBlank(projectId)) {
            return asTenantAdmin(tenant, Flux.defer(() -> this.repository.findUsages(tenant.getId(), null, from, bounded)));
        }
        return this.rbac.doIfAnyPermissions(tenant, List.of(
                        Scope.of(CommonActions.TENANT, tenant.getId(), ADMIN),
                        Scope.of("project", projectId, ADMIN),
                        Scope.of("project", projectId, READ)),
                Flux.defer(() -> this.repository.findUsages(tenant.getId(), projectId, from, bounded)));
    }

    // --- validation ------------------------------------------------------------------------------

    static String requiredText(Map<String, Object> body, String field, int max) {
        String value = optionalText(body, field, max);
        if (value == null) {
            throw AiException.badRequest("MISSING_PARAMETER", field + " is mandatory");
        }
        return value;
    }

    static String optionalText(Map<String, Object> body, String field, int max) {
        Object raw = body == null ? null : body.get(field);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String text)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " must be a string");
        }
        String trimmed = text.trim();
        if (trimmed.length() > max) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " is longer than " + max + " characters");
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    static Integer optionalInt(Map<String, Object> body, String field, int min, int max) {
        Object raw = body == null ? null : body.get(field);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number number) || number.longValue() < min || number.longValue() > max) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " must be an integer between " + min + " and " + max);
        }
        return number.intValue();
    }

    static boolean bool(Map<String, Object> body, String field, boolean fallback) {
        Object raw = body == null ? null : body.get(field);
        if (raw == null) {
            return fallback;
        }
        if (!(raw instanceof Boolean b)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " must be a boolean");
        }
        return b;
    }

    static String kindOf(Object raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String kind = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (!KINDS.contains(kind)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "kind must be one of " + new ArrayList<>(KINDS));
        }
        return kind;
    }

    static String capabilityOf(Object raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String capability = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (!LlmModel.CHAT.equals(capability) && !LlmModel.EMBEDDING.equals(capability)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "capability must be chat or embedding");
        }
        return capability;
    }

    static String modelName(String name) {
        if (!MODEL_NAME.matcher(name).matches()) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "name may only hold letters, digits and . _ : / -");
        }
        return name;
    }

    /**
     * L'URL de base d'un serveur compatible OpenAI ({@code …/v1}) : {@code http} ou {@code https}, un hôte,
     * aucun identifiant dans l'URL, ni requête ni fragment. Le réseau privé est permis — c'est là que
     * tournent les modèles d'un client souverain ; la boucle locale, le lien local et les métadonnées du
     * nœud sont refusés à l'appel par l'adaptateur.
     */
    static String baseUrl(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "base_url is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!scheme.equals("http") && !scheme.equals("https")) || StringUtils.isBlank(uri.getHost())
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "base_url must be an http(s) URL with a host, without credentials, query or fragment");
        }
        return StringUtils.removeEnd(url, "/");
    }
}
