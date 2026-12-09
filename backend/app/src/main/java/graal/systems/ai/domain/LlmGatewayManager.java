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
import graal.systems.ai.ChatOutcome;
import graal.systems.ai.EmbeddingOutcome;
import graal.systems.ai.LlmBudget;
import graal.systems.ai.LlmCaller;
import graal.systems.ai.LlmModel;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.LlmUsage;
import graal.systems.ai.adapter.LlmRepositoryAdapter;
import graal.systems.ai.adapter.LlmUpstreamAdapter;
import graal.systems.ai.port.LlmGatewayInputPort;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.metrics.GraalObservations;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.ObservationRegistry;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * La passerelle LLM souveraine (F7.6, ADR 0080 §2) : chaque appel passe par cinq étapes, dans cet
 * ordre, et aucune n'est sautée.
 *
 * <ol>
 *   <li><strong>Qui</strong> : la clé de projet présentée, ou un jeton graal qui porte {@code /llm/use}
 *       sur le projet nommé ({@link #caller}) ;</li>
 *   <li><strong>Quel modèle</strong> : l'alias demandé, chez le locataire puis sur la plateforme
 *       (404 {@code model_not_found}) ;</li>
 *   <li><strong>Masquage</strong> des données personnelles du prompt ({@link PiiMasker}), si le budget du
 *       projet le demande — c'est le défaut ;</li>
 *   <li><strong>Réservation</strong> atomique des jetons estimés dans la fenêtre du budget (429
 *       {@code llm_quota_exceeded} avec {@code Retry-After} au-delà) ;</li>
 *   <li><strong>Appel</strong> de l'amont, puis réconciliation (jetons réels de l'amont, à défaut
 *       estimés) et ligne du journal d'usage — métadonnées seulement, jamais le contenu.</li>
 * </ol>
 */
@Slf4j
@Service
public class LlmGatewayManager implements LlmGatewayInputPort {

    public static final String USE = "/llm/use";

    private final LlmRepositoryAdapter repository;
    private final LlmUpstreamAdapter upstream;
    private final RbacService rbac;
    private final TenantSecretStore secrets;
    private final AiSettings settings;
    private final JsonMapper json;
    private Clock clock = Clock.systemUTC();

    public LlmGatewayManager(LlmRepositoryAdapter repository, LlmUpstreamAdapter upstream, RbacService rbac,
                             TenantSecretStore secrets, AiSettings settings, JsonMapper json) {
        this.repository = repository;
        this.upstream = upstream;
        this.rbac = rbac;
        this.secrets = secrets;
        this.settings = settings;
        this.json = json;
    }

    /** {@code graal.llm.requests} et {@code graal.llm.tokens} ; facultatif (tests construits à la main). */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * Le modèle d'une métrique : le nom d'un modèle de la PLATEFORME (liste bornée, configurée par son
     * administrateur), {@code tenant} pour un modèle déclaré par un locataire — son nom est choisi par le
     * locataire, il ferait une série par locataire.
     */
    static String modelTag(LlmModel model) {
        if (model == null) {
            return GraalMeter.UNKNOWN;
        }
        return model.platform() ? model.name() : "tenant";
    }

    /** Pour les tests : une horloge fixe. */
    void clock(Clock clock) {
        this.clock = clock;
    }

    // --- 1. qui -----------------------------------------------------------------------------------

    @Override
    public Mono<LlmCaller> caller(Tenant tenant, String projectId) {
        return AiCallers.current().flatMap(auth -> {
            if (AiCallers.isLlmKey(auth)) {
                String keyProject = AiCallers.keyProjectOf(auth);
                if (StringUtils.isNotBlank(projectId) && !projectId.equals(keyProject)) {
                    return Mono.error(AiException.forbidden("key_project_mismatch",
                            "This key belongs to another project than " + projectId));
                }
                String keyId = AiCallers.keyIdOf(auth);
                return Mono.just(new LlmCaller(tenant.getId(), keyProject, "llm-key", keyId, keyId));
            }
            if (StringUtils.isBlank(projectId)) {
                // Le droit d'abord (RightBeforeValidationTest) : sans /llm/use au niveau du locataire, un 403 ;
                // sinon le 400 qui dit quoi nommer.
                return this.rbac.hasPermission(tenant, Scope.of("tenant", tenant.getId(), USE)).flatMap(any -> Mono.error(any
                        ? AiException.badRequest("project_required", "Name the project with the X-Graal-Project header, or call with a project key")
                        : AiException.forbidden("permission_denied", "You need /llm/use on a project, named by the X-Graal-Project header")));
            }
            return this.rbac.doIfPermission(tenant, Scope.of("project", projectId, USE),
                            this.repository.projectExists(tenant.getId(), projectId))
                    .flatMap(exists -> exists
                            ? Mono.just(new LlmCaller(tenant.getId(), projectId, AiCallers.principalType(auth),
                                    AiCallers.principalId(auth), null))
                            : Mono.error(AiException.notFound("project_not_found", "Project " + projectId + " does not exist")));
        });
    }

    // --- API compatible OpenAI ------------------------------------------------------------------

    @Override
    public Mono<ChatOutcome> chat(Tenant tenant, String projectId, Map<String, Object> body) {
        return caller(tenant, projectId).flatMap(caller -> complete(caller, body, "chat"));
    }

    @Override
    public Mono<Flux<String>> chatStream(Tenant tenant, String projectId, Map<String, Object> body) {
        return caller(tenant, projectId).flatMap(caller -> stream(caller, body, "chat"));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Map<String, Object>> embeddings(Tenant tenant, String projectId, Map<String, Object> body) {
        Object input = body == null ? null : body.get("input");
        List<String> inputs = new ArrayList<>();
        if (input instanceof String s) {
            inputs.add(s);
        } else if (input instanceof List<?> list && list.stream().allMatch(String.class::isInstance)) {
            inputs.addAll((List<String>) list);
        }
        String model = body == null ? null : stringOf(body.get("model"));
        return caller(tenant, projectId).flatMap(caller -> {
            if (inputs.isEmpty()) {
                return Mono.error(AiException.badRequest("invalid_input", "input must be a string or an array of strings"));
            }
            return embed(caller, model, inputs, "embedding");
        }).map(outcome -> {
            List<Map<String, Object>> data = new ArrayList<>();
            for (int i = 0; i < outcome.vectors().size(); i++) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("object", "embedding");
                item.put("index", i);
                item.put("embedding", toList(outcome.vectors().get(i)));
                data.add(item);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("object", "list");
            out.put("data", data);
            out.put("model", outcome.model());
            out.put("usage", Map.of("prompt_tokens", outcome.promptTokens(), "total_tokens", outcome.promptTokens()));
            return out;
        });
    }

    @Override
    public Mono<Map<String, Object>> models(Tenant tenant, String projectId) {
        return caller(tenant, projectId).flatMap(caller -> availableModels(caller.tenantId()).collectList()).map(models -> {
            List<Map<String, Object>> data = new ArrayList<>();
            for (LlmModel model : models) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", model.name());
                item.put("object", "model");
                item.put("created", model.created() == null ? 0 : model.created().getEpochSecond());
                item.put("owned_by", model.platform() ? "graal" : model.providerId());
                item.put("capability", model.capability());
                data.add(item);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("object", "list");
            out.put("data", data);
            return out;
        });
    }

    /** Les modèles actifs du locataire, puis ceux de la plateforme qu'un alias du locataire ne masque pas. */
    Flux<LlmModel> availableModels(String tenantId) {
        return this.repository.findModels(tenantId).filter(LlmModel::enabled).collectList().flatMapMany(own -> {
            List<LlmModel> all = new ArrayList<>(own);
            for (LlmModel platform : this.settings.platformModels()) {
                if (own.stream().noneMatch(m -> m.name().equals(platform.name()))) {
                    all.add(platform);
                }
            }
            return Flux.fromIterable(all);
        });
    }

    // --- cœur -------------------------------------------------------------------------------------

    record Resolved(LlmModel model, LlmProvider provider, String apiKey) {
    }

    record Reservation(LlmBudget budget, Instant windowStart, Instant windowEnd, long tokens) {
    }

    record Prepared(Resolved resolved, Map<String, Object> upstreamBody, int promptEstimate, int masked,
                    Reservation reservation, Instant started) {
    }

    @Override
    public Mono<ChatOutcome> complete(LlmCaller caller, Map<String, Object> body, String operation) {
        return traced(caller, operation, () -> completeUntraced(caller, body, operation));
    }

    /** Le span {@code graal.trace.llm.request} ; facultatif. */
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;

    @Autowired(required = false)
    public void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    /**
     * Une requête de la passerelle observée : opération (bornée) en attribut faible cardinalité, locataire
     * et projet en attributs du span. Le span ne part JAMAIS vers le fournisseur : le client de l'amont
     * n'est pas instrumenté (aucun {@code traceparent} chez un tiers).
     */
    private <T> Mono<T> traced(LlmCaller caller, String operation, java.util.function.Supplier<Mono<T>> source) {
        return GraalObservations.observe(this.observationRegistry, GraalObservations.LLM_REQUEST, "llm request",
                KeyValues.of(GraalObservations.kv("graal.llm.operation", operation)),
                KeyValues.of(GraalObservations.kv(GraalObservations.TENANT_ID, caller == null ? null : caller.tenantId()),
                        GraalObservations.kv(GraalObservations.PROJECT_ID, caller == null ? null : caller.projectId())),
                null, null, source);
    }

    private Mono<ChatOutcome> completeUntraced(LlmCaller caller, Map<String, Object> body, String operation) {
        return prepareChat(caller, body).flatMap(prepared -> this.upstream
                .chat(prepared.resolved().provider(), prepared.resolved().apiKey(), prepared.upstreamBody())
                .flatMap(response -> {
                    String alias = prepared.resolved().model().name();
                    Map<String, Object> rewritten = new LinkedHashMap<>(response);
                    rewritten.put("model", alias);
                    String text = firstChoiceText(response);
                    int prompt = usageOf(response, "prompt_tokens", prepared.promptEstimate());
                    int completion = usageOf(response, "completion_tokens", TokenEstimator.ofText(text));
                    if (!(response.get("usage") instanceof Map<?, ?>)) {
                        rewritten.put("usage", Map.of("prompt_tokens", prompt, "completion_tokens", completion,
                                "total_tokens", prompt + completion));
                    }
                    ChatOutcome outcome = new ChatOutcome(rewritten, text, alias, prompt, completion, prepared.masked());
                    return finish(caller, prepared, operation, prompt, completion, 200, null).thenReturn(outcome);
                })
                .onErrorResume(e -> fail(caller, prepared, operation, e).then(Mono.error(e))));
    }

    Mono<Flux<String>> stream(LlmCaller caller, Map<String, Object> body, String operation) {
        return prepareChat(caller, body).map(prepared -> {
            Map<String, Object> upstreamBody = new LinkedHashMap<>(prepared.upstreamBody());
            upstreamBody.put("stream", true);
            upstreamBody.put("stream_options", Map.of("include_usage", true));
            String alias = prepared.resolved().model().name();
            AtomicInteger promptTokens = new AtomicInteger(-1);
            AtomicInteger completionTokens = new AtomicInteger(-1);
            AtomicInteger characters = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            return this.upstream.chatStream(prepared.resolved().provider(), prepared.resolved().apiKey(), upstreamBody)
                    .map(data -> rewriteChunk(data, alias, promptTokens, completionTokens, characters))
                    .concatWith(Flux.just("[DONE]"))
                    .doOnError(failure::set)
                    .doFinally(signal -> {
                        Throwable error = failure.get();
                        Mono<Void> end;
                        if (error != null) {
                            end = fail(caller, prepared, operation, error);
                        } else {
                            int prompt = promptTokens.get() >= 0 ? promptTokens.get() : prepared.promptEstimate();
                            int completion = completionTokens.get() >= 0 ? completionTokens.get() : (characters.get() + 3) / 4;
                            end = finish(caller, prepared, operation, prompt, completion, 200, null);
                        }
                        end.subscribe(null, e -> log.error("Passerelle LLM : réconciliation du flux perdue ({})", e.toString()));
                    });
        });
    }

    @SuppressWarnings("unchecked")
    private String rewriteChunk(String data, String alias, AtomicInteger prompt, AtomicInteger completion, AtomicInteger characters) {
        try {
            Map<String, Object> chunk = this.json.readValue(data, LinkedHashMap.class);
            chunk.put("model", alias);
            if (chunk.get("usage") instanceof Map<?, ?> usage) {
                if (usage.get("prompt_tokens") instanceof Number n) {
                    prompt.set(n.intValue());
                }
                if (usage.get("completion_tokens") instanceof Number n) {
                    completion.set(n.intValue());
                }
            }
            if (chunk.get("choices") instanceof List<?> choices) {
                for (Object choice : choices) {
                    if (choice instanceof Map<?, ?> c && c.get("delta") instanceof Map<?, ?> delta
                            && delta.get("content") instanceof String text) {
                        characters.addAndGet(text.length());
                    }
                }
            }
            return this.json.writeValueAsString(chunk);
        } catch (RuntimeException e) {
            // Un morceau illisible passe tel quel : le client OpenAI saura, ou non, le lire.
            return data;
        }
    }

    @SuppressWarnings("unchecked")
    Mono<Prepared> prepareChat(LlmCaller caller, Map<String, Object> body) {
        if (body == null || !(body.get("messages") instanceof List<?> rawMessages) || rawMessages.isEmpty()
                || !rawMessages.stream().allMatch(m -> m instanceof Map<?, ?> map && map.get("role") instanceof String)) {
            return Mono.error(AiException.badRequest("invalid_messages", "messages must be a non-empty array of {role, content}"));
        }
        int maxTokens;
        try {
            maxTokens = maxTokens(body);
        } catch (AiException e) {
            return Mono.error(e);
        }
        String requested = stringOf(body.get("model"));
        Instant started = this.clock.instant();
        return resolve(caller.tenantId(), requested, LlmModel.CHAT).flatMap(resolved -> budgetOf(caller).flatMap(budget -> {
            List<Map<String, Object>> messages = new ArrayList<>();
            int masked = 0;
            for (Object raw : rawMessages) {
                Map<String, Object> message = new LinkedHashMap<>((Map<String, Object>) raw);
                if (budget.piiMasking()) {
                    Object content = message.get("content");
                    if (content instanceof String text) {
                        PiiMasker.Masked m = PiiMasker.mask(text);
                        message.put("content", m.text());
                        masked += m.count();
                    } else if (content instanceof List<?> parts) {
                        List<Object> out = new ArrayList<>();
                        for (Object part : parts) {
                            if (part instanceof Map<?, ?> p && p.get("text") instanceof String text) {
                                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) p);
                                PiiMasker.Masked m = PiiMasker.mask(text);
                                copy.put("text", m.text());
                                masked += m.count();
                                out.add(copy);
                            } else {
                                out.add(part);
                            }
                        }
                        message.put("content", out);
                    }
                }
                messages.add(message);
            }
            int promptEstimate = TokenEstimator.ofMessages(messages);
            Map<String, Object> upstreamBody = new LinkedHashMap<>(body);
            upstreamBody.put("model", resolved.model().upstreamModel());
            upstreamBody.put("messages", messages);
            upstreamBody.put("max_tokens", maxTokens);
            upstreamBody.remove("max_completion_tokens");
            upstreamBody.remove("stream");
            upstreamBody.remove("stream_options");
            int maskedCount = masked;
            return reserve(caller, budget, promptEstimate + maxTokens)
                    .map(reservation -> new Prepared(resolved, upstreamBody, promptEstimate, maskedCount, reservation, started));
        }));
    }

    @Override
    public Mono<EmbeddingOutcome> embed(LlmCaller caller, String model, List<String> inputs, String operation) {
        return traced(caller, operation, () -> embedUntraced(caller, model, inputs, operation));
    }

    private Mono<EmbeddingOutcome> embedUntraced(LlmCaller caller, String model, List<String> inputs, String operation) {
        if (inputs == null || inputs.isEmpty()) {
            return Mono.error(AiException.badRequest("invalid_input", "input must not be empty"));
        }
        Instant started = this.clock.instant();
        return resolve(caller.tenantId(), model, LlmModel.EMBEDDING).flatMap(resolved -> budgetOf(caller).flatMap(budget -> {
            List<String> texts = new ArrayList<>();
            int masked = 0;
            int estimate = 0;
            for (String input : inputs) {
                String text = input;
                if (budget.piiMasking()) {
                    PiiMasker.Masked m = PiiMasker.mask(input);
                    text = m.text();
                    masked += m.count();
                }
                estimate += TokenEstimator.ofText(text);
                texts.add(text);
            }
            int maskedCount = masked;
            int promptEstimate = Math.max(1, estimate);
            Map<String, Object> upstreamBody = new LinkedHashMap<>();
            upstreamBody.put("model", resolved.model().upstreamModel());
            upstreamBody.put("input", texts);
            return reserve(caller, budget, promptEstimate).flatMap(reservation -> {
                Prepared prepared = new Prepared(resolved, upstreamBody, promptEstimate, maskedCount, reservation, started);
                return this.upstream.embeddings(resolved.provider(), resolved.apiKey(), upstreamBody)
                        .flatMap(response -> {
                            List<float[]> vectors = vectorsOf(response, texts.size());
                            int prompt = usageOf(response, "prompt_tokens", promptEstimate);
                            EmbeddingOutcome outcome = new EmbeddingOutcome(vectors, resolved.model().name(), prompt, maskedCount);
                            return finish(caller, prepared, operation, prompt, 0, 200, null).thenReturn(outcome);
                        })
                        .onErrorResume(e -> fail(caller, prepared, operation, e).then(Mono.error(e)));
            });
        }));
    }

    // --- 2. quel modèle -------------------------------------------------------------------------

    Mono<Resolved> resolve(String tenantId, String requested, String capability) {
        String name = StringUtils.isNotBlank(requested) ? requested.trim() : this.settings.defaultModel(capability).orElse(null);
        if (name == null) {
            // Sans modèle de plateforme pour cette capacité (ADR 0115) : le premier modèle actif déclaré par le locataire.
            return this.repository.findModels(tenantId)
                    .filter(model -> model.enabled() && capability.equals(model.capability()))
                    .map(LlmModel::name)
                    .sort()
                    .next()
                    .switchIfEmpty(Mono.error(() -> AiException.badRequest("model_required",
                            "Name the model: no default " + capability + " model is configured, and this tenant declares none")))
                    .flatMap(first -> resolve(tenantId, first, capability));
        }
        Mono<Resolved> own = this.repository.findModelByName(tenantId, name)
                .filter(LlmModel::enabled)
                .flatMap(model -> {
                    if (!capability.equals(model.capability())) {
                        return Mono.error(AiException.badRequest("model_capability",
                                "The model `" + name + "` is a " + model.capability() + " model, not a " + capability + " model"));
                    }
                    if (LlmProvider.PLATFORM_ID.equals(model.providerId())) {
                        return Mono.justOrEmpty(this.settings.platformProvider())
                                .map(p -> new Resolved(model, p, this.settings.platformApiKey()));
                    }
                    return this.repository.findProvider(tenantId, model.providerId())
                            .filter(LlmProvider::enabled)
                            .map(provider -> new Resolved(model, provider, openKey(tenantId, provider)));
                });
        Mono<Resolved> platform = Mono.defer(() -> Mono.justOrEmpty(this.settings.platformModels().stream()
                        .filter(m -> m.name().equals(name) && m.capability().equals(capability))
                        .findFirst())
                .flatMap(model -> Mono.justOrEmpty(this.settings.platformProvider())
                        .map(p -> new Resolved(model, p, this.settings.platformApiKey()))));
        return own.switchIfEmpty(platform)
                .switchIfEmpty(Mono.error(() -> AiException.notFound("model_not_found",
                        "The model `" + name + "` does not exist or you do not have access to it")));
    }

    String openKey(String tenantId, LlmProvider provider) {
        if (provider.apiKey() == null || provider.apiKey().isBlank()) {
            return null;
        }
        return this.secrets.open(tenant(tenantId), LlmAdminManager.providerKeyName(provider.id()), provider.apiKey());
    }

    static Tenant tenant(String tenantId) {
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        return tenant;
    }

    // --- 4. budget ------------------------------------------------------------------------------

    Mono<LlmBudget> budgetOf(LlmCaller caller) {
        return this.repository.findBudget(caller.tenantId(), caller.projectId())
                .defaultIfEmpty(defaultBudget(caller.tenantId(), caller.projectId()));
    }

    LlmBudget defaultBudget(String tenantId, String projectId) {
        return new LlmBudget(tenantId, projectId, LlmBudget.DAY, this.settings.defaultDailyTokenLimit(), true, null);
    }

    /** La fenêtre courante d'un budget : le jour UTC, ou le mois UTC. */
    static Instant[] window(String period, Instant now) {
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        if (LlmBudget.MONTH.equals(period)) {
            LocalDate first = day.withDayOfMonth(1);
            return new Instant[]{first.atStartOfDay(ZoneOffset.UTC).toInstant(), first.plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant()};
        }
        return new Instant[]{day.atStartOfDay(ZoneOffset.UTC).toInstant(), day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()};
    }

    Mono<Reservation> reserve(LlmCaller caller, LlmBudget budget, long tokens) {
        Instant now = this.clock.instant();
        Instant[] window = window(budget.period(), now);
        return this.repository.reserve(caller.tenantId(), caller.projectId(), budget.period(), window[0], window[1],
                        budget.tokenLimit(), tokens)
                .map(consumption -> new Reservation(budget, window[0], window[1], tokens))
                .switchIfEmpty(Mono.error(() -> AiException.tooManyRequests("llm_quota_exceeded",
                        "The token budget of project " + caller.projectId() + " (" + budget.tokenLimit() + " per "
                                + budget.period() + ") is exhausted; it resets at " + window[1],
                        Duration.between(now, window[1]).toSeconds())));
    }

    // --- 5. réconciliation et journal ---------------------------------------------------------------

    private Mono<Void> finish(LlmCaller caller, Prepared prepared, String operation, int prompt, int completion,
                              int status, String errorCode) {
        Instant now = this.clock.instant();
        String model = modelTag(prepared.resolved().model());
        GraalMeter.LLM_REQUESTS.timer(this.meterRegistry, model, status >= 200 && status < 300 ? "ok" : "error")
                .record(Duration.between(prepared.started(), now));
        if (prompt > 0) {
            GraalMeter.LLM_TOKENS.counter(this.meterRegistry, model, "in").increment(prompt);
        }
        if (completion > 0) {
            GraalMeter.LLM_TOKENS.counter(this.meterRegistry, model, "out").increment(completion);
        }
        LlmUsage usage = new LlmUsage(UUID.randomUUID().toString(), caller.tenantId(), caller.projectId(), caller.keyId(),
                caller.principalType(), caller.principalId(), prepared.resolved().model().name(), operation, prompt,
                completion, Duration.between(prepared.started(), now).toMillis(), status, errorCode, prepared.masked(), now);
        Mono<Void> touch = caller.keyId() == null ? Mono.empty() : this.repository.touchKey(caller.tenantId(), caller.keyId(), now);
        return this.repository.settle(caller.tenantId(), caller.projectId(), prepared.reservation().windowStart(),
                        prepared.reservation().tokens(), (long) prompt + completion)
                .then(this.repository.recordUsage(usage))
                .then(touch)
                .onErrorResume(e -> {
                    // Le journal ne fait jamais échouer l'appel qu'il décrit : la réponse est déjà là.
                    log.error("Passerelle LLM : usage non enregistré pour le projet {} ({})", caller.projectId(), e.toString());
                    return Mono.empty();
                });
    }

    private Mono<Void> fail(LlmCaller caller, Prepared prepared, String operation, Throwable error) {
        int status = error instanceof AiException ai ? ai.status() : error instanceof InternalException ? 400 : 500;
        String code = error instanceof AiException ai ? ai.code() : error.getClass().getSimpleName();
        return finish(caller, prepared, operation, 0, 0, status, code);
    }

    // --- outillage ------------------------------------------------------------------------------

    int maxTokens(Map<String, Object> body) {
        Object raw = body.get("max_tokens") != null ? body.get("max_tokens") : body.get("max_completion_tokens");
        if (raw == null) {
            return this.settings.defaultMaxTokens();
        }
        if (!(raw instanceof Number number) || number.longValue() < 1) {
            throw AiException.badRequest("invalid_max_tokens", "max_tokens must be a positive integer");
        }
        return (int) Math.min(number.longValue(), this.settings.maxCompletionTokens());
    }

    static String stringOf(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    static String firstChoiceText(Map<String, Object> response) {
        if (response.get("choices") instanceof List<?> choices && !choices.isEmpty()
                && choices.getFirst() instanceof Map<?, ?> choice && choice.get("message") instanceof Map<?, ?> message
                && message.get("content") instanceof String text) {
            return text;
        }
        return "";
    }

    static int usageOf(Map<String, Object> response, String field, int fallback) {
        if (response.get("usage") instanceof Map<?, ?> usage && usage.get(field) instanceof Number n) {
            return n.intValue();
        }
        return fallback;
    }

    static List<float[]> vectorsOf(Map<String, Object> response, int expected) {
        if (!(response.get("data") instanceof List<?> data) || data.size() != expected) {
            throw AiException.upstream("upstream_error", "The model server returned " + (response.get("data") instanceof List<?> l ? l.size() : 0)
                    + " vectors for " + expected + " inputs");
        }
        List<Map<?, ?>> items = new ArrayList<>();
        for (Object item : data) {
            if (!(item instanceof Map<?, ?> map) || !(map.get("embedding") instanceof List<?>)) {
                throw AiException.upstream("upstream_error", "The model server returned a malformed embedding");
            }
            items.add(map);
        }
        items.sort((a, b) -> Integer.compare(indexOf(a), indexOf(b)));
        List<float[]> vectors = new ArrayList<>();
        for (Map<?, ?> item : items) {
            List<?> values = (List<?>) item.get("embedding");
            float[] vector = new float[values.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = values.get(i) instanceof Number n ? n.floatValue() : 0f;
            }
            vectors.add(vector);
        }
        return vectors;
    }

    private static int indexOf(Map<?, ?> item) {
        return item.get("index") instanceof Number n ? n.intValue() : 0;
    }

    static List<Float> toList(float[] vector) {
        List<Float> out = new ArrayList<>(vector.length);
        for (float v : vector) {
            out.add(v);
        }
        return out;
    }
}
