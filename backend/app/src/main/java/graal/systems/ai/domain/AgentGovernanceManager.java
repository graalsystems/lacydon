package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AgentApproval;
import graal.systems.ai.AgentDecision;
import graal.systems.ai.AgentEvent;
import graal.systems.ai.AgentPolicy;
import graal.systems.ai.AgentRequest;
import graal.systems.ai.ComputeLimits;
import graal.systems.ai.AiException;
import graal.systems.ai.adapter.AgentRepositoryAdapter;
import graal.systems.ai.port.AgentAdminInputPort;
import graal.systems.ai.port.AgentGovernanceInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.Disposable;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * La gouvernance des agents (F8.3 à F8.6, ADR 0080 §6), appliquée dans graal-api — pas seulement dans
 * le serveur MCP : un agent qui appelle l'API directement y est soumis de même.
 *
 * <h2>La décision, dans cet ordre</h2>
 * <ol>
 *   <li>pas de politique : la requête passe comme avant ({@code UNGOVERNED}), et figure au fil ;</li>
 *   <li>politique révoquée : <strong>403 {@code AGENT_REVOKED}</strong>, à la requête suivante, sans
 *       attendre l'expiration du jeton (F8.4) ;</li>
 *   <li>opération hors des motifs permis : 403 {@code AGENT_OPERATION_NOT_ALLOWED} ; projet hors de la
 *       liste : 403 {@code AGENT_PROJECT_NOT_ALLOWED} ; hors des heures : 403 {@code AGENT_OUTSIDE_HOURS} ;
 *       plafond horaire atteint : 429 {@code AGENT_RATE_LIMITED} ;</li>
 *   <li>validation présentée ({@code X-Graal-Approval}) : rejouée UNE fois si elle est accordée et que
 *       l'empreinte de la requête est celle qui a été validée ;</li>
 *   <li>opération soumise à validation : la requête est figée (corps scellé par le coffre du locataire)
 *       et l'agent reçoit <strong>202 {@code approval_required}</strong> (F8.5).</li>
 * </ol>
 *
 * <h2>Valider</h2>
 * <p>Un humain (jamais un jeton machine), ré-authentifié depuis moins de
 * {@code graal.ai.approval.reauthentication-max-age} (revendication {@code auth_time} du jeton), qui porte
 * {@code /approval/decide} sur le projet visé ou le locataire, et qui n'est ni l'auteur de la politique
 * ni un propriétaire de l'identité de l'agent. Les deux gestes — la demande et la décision — sont des
 * écritures, donc deux lignes du journal d'audit.</p>
 */
@Slf4j
@Service
public class AgentGovernanceManager implements AgentGovernanceInputPort, AgentAdminInputPort {

    public static final String AGENT_READ = "/agent/read";
    public static final String AGENT_ADMIN = "/agent/admin";
    public static final String APPROVAL_READ = "/approval/read";
    public static final String APPROVAL_DECIDE = "/approval/decide";
    public static final String AUDIT_READ = "/audit/read";

    /** L'opération par laquelle un agent suit sa propre validation : toujours permise. */
    static final String OWN_APPROVAL_OPERATION = "findAgentApprovalById";
    static final int MAX_BODY = 1024 * 1024;

    private final AgentRepositoryAdapter repository;
    private final RbacService rbac;
    private final TenantSecretStore secrets;
    private final Duration reauthentication;
    private final Duration ttl;
    /** Le canal entre répliques du fil en direct : chaque réplique y lit l'identifiant d'un appel et le relit en base. */
    static final String CHANNEL = "graal_agent_activity";

    private final Sinks.Many<AgentEvent> live = Sinks.many().multicast().directBestEffort();
    private final ReplicaBus bus;
    private Disposable listening;
    private Clock clock = Clock.systemUTC();

    public AgentGovernanceManager(AgentRepositoryAdapter repository, RbacService rbac, TenantSecretStore secrets,
                                  ObjectProvider<ReplicaBus> bus,
                                  @Value("${graal.ai.approval.reauthentication-max-age:PT5M}") Duration reauthentication,
                                  @Value("${graal.ai.approval.ttl:PT24H}") Duration ttl) {
        this.repository = repository;
        this.rbac = rbac;
        this.secrets = secrets;
        this.bus = bus.getIfAvailable();
        this.reauthentication = reauthentication;
        this.ttl = ttl;
    }

    /**
     * Deux répliques de graal-api en dev : un appel servi par l'une doit paraître au fil ouvert sur
     * l'autre. Chaque appel est publié sur {@link ReplicaBus} (son locataire et son identifiant, jamais le
     * document) ; chaque réplique le relit en base et le diffuse à ses abonnés. Sans bus (tests), la
     * diffusion reste locale.
     */
    @PostConstruct
    void listen() {
        if (this.bus == null) {
            return;
        }
        this.listening = this.bus.listen(CHANNEL)
                .filter(message -> !ReplicaBus.RESYNC.equals(message) && message.contains(":"))
                .concatMap(message -> {
                    int colon = message.indexOf(':');
                    return this.repository.findEvent(message.substring(0, colon), message.substring(colon + 1))
                            .onErrorResume(e -> Mono.empty());
                })
                .subscribe(event -> this.live.tryEmitNext(event),
                        e -> log.error("Fil des agents : écoute entre répliques interrompue ({})", e.toString()));
    }

    @PreDestroy
    void stop() {
        if (this.listening != null) {
            this.listening.dispose();
        }
    }

    private Mono<Void> broadcast(AgentEvent event) {
        if (this.bus == null) {
            this.live.tryEmitNext(event);
            return Mono.empty();
        }
        return this.bus.publish(CHANNEL, event.tenantId() + ":" + event.id())
                .onErrorResume(e -> {
                    this.live.tryEmitNext(event);
                    return Mono.empty();
                });
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    static Tenant tenant(String id) {
        return LlmGatewayManager.tenant(id);
    }

    // --- la décision -----------------------------------------------------------------------------

    static boolean matches(List<String> patterns, String value) {
        if (value == null) {
            return false;
        }
        for (String pattern : patterns) {
            String regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
            if (value.matches(regex)) {
                return true;
            }
        }
        return false;
    }

    static boolean withinHours(AgentPolicy.ActiveHours hours, Instant now) {
        if (hours == null) {
            return true;
        }
        ZonedDateTime at = now.atZone(ZoneOffset.UTC);
        if (hours.days() != null && !hours.days().isEmpty() && !hours.days().contains(at.getDayOfWeek().getValue())) {
            return false;
        }
        int h = at.getHour();
        return hours.from() <= hours.to() ? h >= hours.from() && h < hours.to() : h >= hours.from() || h < hours.to();
    }

    @Override
    public Mono<AgentDecision> decide(AgentRequest r) {
        return this.repository.findPolicyByPrincipal(r.tenantId(), r.principalId())
                .flatMap(policy -> decide(r, policy))
                .defaultIfEmpty(AgentDecision.ungoverned());
    }

    private Mono<AgentDecision> decide(AgentRequest r, AgentPolicy p) {
        Instant now = this.clock.instant();
        String operation = r.operationId() != null ? r.operationId() : r.method() + " " + r.path();
        if (p.revoked() != null) {
            return Mono.just(AgentDecision.deny(p.id(), 403, "AGENT_REVOKED", "This agent was revoked on " + p.revoked()
                    + (p.revokedReason() == null ? "" : " : " + p.revokedReason()), null));
        }
        if (OWN_APPROVAL_OPERATION.equals(r.operationId())) {
            return Mono.just(AgentDecision.allow(p.id()));
        }
        if (p.allowedOperations() != null && !matches(p.allowedOperations(), operation)) {
            return Mono.just(AgentDecision.deny(p.id(), 403, "AGENT_OPERATION_NOT_ALLOWED", "The policy of this agent does not allow " + operation, null));
        }
        if (p.allowedProjects() != null && r.projectId() != null && !p.allowedProjects().contains(r.projectId())) {
            return Mono.just(AgentDecision.deny(p.id(), 403, "AGENT_PROJECT_NOT_ALLOWED", "The policy of this agent does not allow project " + r.projectId(), null));
        }
        if (!withinHours(p.activeHours(), now)) {
            return Mono.just(AgentDecision.deny(p.id(), 403, "AGENT_OUTSIDE_HOURS", "The policy of this agent does not allow calls at this hour (UTC)", null));
        }
        Mono<AgentDecision> rest = Mono.defer(() -> {
            if (r.approvalId() != null) {
                return Mono.just(new AgentDecision(AgentDecision.Kind.REPLAY, 0, null, null, p.id(), r.approvalId(), null));
            }
            if (p.approvalOperations() != null && matches(p.approvalOperations(), operation)) {
                return Mono.just(new AgentDecision(AgentDecision.Kind.APPROVAL, 202, "approval_required",
                        "A human must approve " + operation + " for this agent", p.id(), null, null));
            }
            return Mono.just(AgentDecision.allow(p.id()));
        });
        if (p.maxRequestsPerHour() == null) {
            return rest;
        }
        return this.repository.countAllowed(r.tenantId(), r.principalId(), now.minus(Duration.ofHours(1))).flatMap(n -> n >= p.maxRequestsPerHour()
                ? Mono.just(AgentDecision.deny(p.id(), 429, "AGENT_RATE_LIMITED", "This agent reached its limit of "
                        + p.maxRequestsPerHour() + " requests per hour", 60L))
                : rest);
    }

    static String fingerprint(AgentRequest r, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((r.method() + "\n" + r.path() + "\n" + StringUtils.defaultString(r.query()) + "\n").getBytes(StandardCharsets.UTF_8));
            digest.update(body == null ? new byte[0] : body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sealKey(String approvalId) {
        return "agent-approval:" + approvalId + ":body";
    }

    @Override
    public Mono<AgentDecision> requestApproval(AgentRequest r, AgentDecision d, byte[] body, String contentType) {
        if (body != null && body.length > MAX_BODY) {
            return Mono.just(AgentDecision.deny(d.policyId(), 413, "APPROVAL_BODY_TOO_LARGE", "The body of an action to approve is limited to 1 MiB", null));
        }
        Instant now = this.clock.instant();
        String id = UUID.randomUUID().toString();
        String sealed = body == null || body.length == 0 ? null
                : this.secrets.seal(tenant(r.tenantId()), sealKey(id), Base64.getEncoder().encodeToString(body));
        AgentApproval approval = new AgentApproval(id, r.tenantId(), r.principalId(), d.policyId(), r.operationId(), r.method(), r.path(),
                r.query(), sealed, fingerprint(r, body), contentType, r.projectId(), "pending", now, now.plus(this.ttl), null, null, null,
                null, null, r.method() + " " + r.path());
        return this.repository.createApproval(approval)
                .thenReturn(new AgentDecision(AgentDecision.Kind.APPROVAL, 202, "approval_required", d.message(), d.policyId(), id, null));
    }

    @Override
    public Mono<AgentDecision> consumeApproval(AgentRequest r, AgentDecision d, byte[] body) {
        Instant now = this.clock.instant();
        return this.repository.findApproval(r.tenantId(), r.approvalId())
                .filter(a -> a.principalId().equals(r.principalId()))
                .flatMap(a -> {
                    if ("pending".equals(a.status())) {
                        return Mono.just(new AgentDecision(AgentDecision.Kind.DENY, 409, "APPROVAL_PENDING", "Approval " + a.id() + " is still pending",
                                d.policyId(), a.id(), null));
                    }
                    if ("rejected".equals(a.status())) {
                        return Mono.just(AgentDecision.deny(d.policyId(), 403, "APPROVAL_REJECTED", "Approval " + a.id() + " was rejected"
                                + (a.comment() == null ? "" : " : " + a.comment()), null));
                    }
                    if (!"approved".equals(a.status())) {
                        return Mono.just(AgentDecision.deny(d.policyId(), 409, "APPROVAL_ALREADY_USED", "Approval " + a.id() + " is " + a.status(), null));
                    }
                    if (a.expires().isBefore(now)) {
                        return Mono.just(AgentDecision.deny(d.policyId(), 403, "APPROVAL_EXPIRED", "Approval " + a.id() + " expired", null));
                    }
                    if (!MessageDigest.isEqual(a.fingerprint().getBytes(StandardCharsets.UTF_8), fingerprint(r, body).getBytes(StandardCharsets.UTF_8))) {
                        return Mono.just(AgentDecision.deny(d.policyId(), 409, "APPROVAL_MISMATCH",
                                "This request is not the one that was approved (method, path, query and body must be identical)", null));
                    }
                    return this.repository.transition(r.tenantId(), a.id(), "approved", "consumed", null, null, now)
                            .map(consumed -> new AgentDecision(AgentDecision.Kind.REPLAY, 0, null, null, d.policyId(), a.id(), null))
                            .defaultIfEmpty(AgentDecision.deny(d.policyId(), 409, "APPROVAL_ALREADY_USED", "Approval " + a.id() + " was already used", null));
                })
                .defaultIfEmpty(AgentDecision.deny(d.policyId(), 404, "APPROVAL_NOT_FOUND", "Approval " + r.approvalId() + " does not exist", null));
    }

    @Override
    public Mono<Void> record(AgentRequest r, AgentDecision d, int status) {
        String outcome = switch (d.kind()) {
            case DENY -> "denied";
            case APPROVAL -> "approval_required";
            case REPLAY -> "approved_replay";
            default -> "allowed";
        };
        AgentEvent event = new AgentEvent(UUID.randomUUID().toString(), r.tenantId(), r.principalId(), d.policyId(), r.operationId(),
                r.method(), r.path(), r.projectId(), outcome, status, d.code(), d.approvalId(), this.clock.instant());
        Mono<Void> outcomeOfReplay = d.kind() == AgentDecision.Kind.REPLAY && d.approvalId() != null
                ? this.repository.recordOutcome(r.tenantId(), d.approvalId(), status) : Mono.empty();
        return this.repository.recordEvent(event)
                .then(outcomeOfReplay)
                .then(Mono.defer(() -> broadcast(event)))
                .onErrorResume(e -> {
                    log.error("Fil des agents : appel de {} non enregistré ({})", r.principalId(), e.toString());
                    return Mono.empty();
                });
    }

    // --- administration : politiques ---------------------------------------------------------------

    private Scope onTenant(Tenant tenant, String permission) {
        return Scope.of(CommonActions.TENANT, tenant.getId(), permission);
    }

    @Override
    public Flux<AgentPolicy> findPolicies(Tenant tenant) {
        return this.rbac.doIfAnyPermissions(tenant, List.of(onTenant(tenant, AGENT_READ), onTenant(tenant, AGENT_ADMIN)),
                Flux.defer(() -> this.repository.findPolicies(tenant.getId())));
    }

    @Override
    public Mono<AgentPolicy> findPolicy(Tenant tenant, String id) {
        return this.rbac.doIfAnyPermissions(tenant, List.of(onTenant(tenant, AGENT_READ), onTenant(tenant, AGENT_ADMIN)),
                Mono.defer(() -> policyOf(tenant, id)));
    }

    private Mono<AgentPolicy> policyOf(Tenant tenant, String id) {
        return this.repository.findPolicy(tenant.getId(), id)
                .switchIfEmpty(Mono.error(() -> AiException.notFound("AGENT_POLICY_NOT_FOUND", "Policy " + id + " does not exist")));
    }

    @SuppressWarnings("unchecked")
    static List<String> stringList(Map<String, Object> body, String field) {
        Object raw = body.get(field);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof List<?> list) || !list.stream().allMatch(x -> x instanceof String s && !s.isBlank() && s.length() <= 255)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " must be an array of non-empty strings");
        }
        if (list.size() > 500) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", field + " holds at most 500 entries");
        }
        return List.copyOf((List<String>) list);
    }

    @SuppressWarnings("unchecked")
    static AgentPolicy.ActiveHours hours(Map<String, Object> body) {
        Object raw = body.get("active_hours");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map) || !(map.get("from") instanceof Number from) || !(map.get("to") instanceof Number to)
                || from.intValue() < 0 || from.intValue() > 23 || to.intValue() < 0 || to.intValue() > 24) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "active_hours must be {from: 0-23, to: 0-24, days?: [1-7]}");
        }
        List<Integer> days = new ArrayList<>();
        if (map.get("days") instanceof List<?> list) {
            for (Object d : list) {
                if (!(d instanceof Number n) || n.intValue() < 1 || n.intValue() > 7) {
                    throw AiException.badRequest("WRONG_TYPE_PARAMETER", "active_hours.days are ISO days, 1 (Monday) to 7");
                }
                days.add(n.intValue());
            }
        }
        return new AgentPolicy.ActiveHours(from.intValue(), to.intValue(), days);
    }

    static final java.util.Set<String> COMPUTE_FIELDS = java.util.Set.of("allowed_instance_types", "allowed_job_types",
            "max_run_duration_seconds", "max_concurrent_runs", "max_run_cost", "max_daily_cost");

    /** Un montant : un nombre positif ou nul, jamais une chaîne (pas d'ambiguïté de format), borné à un million. */
    static java.math.BigDecimal amount(Map<?, ?> compute, String field) {
        Object raw = compute.get(field);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number number)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits." + field + " must be a number");
        }
        java.math.BigDecimal value = new java.math.BigDecimal(number.toString());
        if (value.signum() < 0 || value.compareTo(java.math.BigDecimal.valueOf(1_000_000)) > 0) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits." + field + " must be between 0 and 1000000");
        }
        return value;
    }

    /**
     * Les garde-fous de calcul de la politique ({@code compute_limits}) : un objet, jamais une valeur nue. Un champ
     * inconnu est refusé (400) : une faute de frappe ne doit pas laisser une borne en moins sans que personne le voie.
     * {@code null} (ou un objet sans aucune borne) = aucun garde-fou.
     */
    @SuppressWarnings("unchecked")
    static ComputeLimits computeLimits(Map<String, Object> body) {
        Object raw = body.get("compute_limits");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits must be an object");
        }
        for (Object key : map.keySet()) {
            if (!COMPUTE_FIELDS.contains(String.valueOf(key))) {
                throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits has no field " + key + " (fields: " + new java.util.TreeSet<>(COMPUTE_FIELDS) + ")");
            }
        }
        Map<String, Object> compute = (Map<String, Object>) map;
        Long duration = null;
        if (compute.get("max_run_duration_seconds") != null) {
            if (!(compute.get("max_run_duration_seconds") instanceof Number n) || n.longValue() < 60 || n.longValue() > 7L * 24 * 3600) {
                throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits.max_run_duration_seconds must be an integer between 60 and 604800");
            }
            duration = n.longValue();
        }
        Integer concurrent = null;
        if (compute.get("max_concurrent_runs") != null) {
            if (!(compute.get("max_concurrent_runs") instanceof Number n) || n.longValue() < 1 || n.longValue() > 10_000) {
                throw AiException.badRequest("WRONG_TYPE_PARAMETER", "compute_limits.max_concurrent_runs must be an integer between 1 and 10000");
            }
            concurrent = n.intValue();
        }
        ComputeLimits limits = new ComputeLimits(stringList(compute, "allowed_instance_types"), stringList(compute, "allowed_job_types"),
                duration, concurrent, amount(compute, "max_run_cost"), amount(compute, "max_daily_cost"));
        return limits.allowedInstanceTypes() == null && limits.allowedJobTypes() == null && duration == null && concurrent == null
                && limits.maxRunCost() == null && limits.maxDailyCost() == null ? null : limits;
    }

    @Override
    public Mono<AgentPolicy> createPolicy(Tenant tenant, Map<String, Object> body) {
        return this.rbac.doIfPermission(tenant, onTenant(tenant, AGENT_ADMIN), Mono.defer(() -> {
            String principal = LlmAdminManager.requiredText(body, "principal_id", 255);
            String description = LlmAdminManager.optionalText(body, "description", 2000);
            List<String> operations = stringList(body, "allowed_operations");
            List<String> projects = stringList(body, "allowed_projects");
            List<String> approvals = stringList(body, "approval_operations");
            Integer max = LlmAdminManager.optionalInt(body, "max_requests_per_hour", 1, 1_000_000);
            AgentPolicy.ActiveHours activeHours = hours(body);
            ComputeLimits compute = computeLimits(body);
            String explicitName = LlmAdminManager.optionalText(body, "name", 128);
            return this.repository.principalName(tenant.getId(), principal)
                    .switchIfEmpty(Mono.error(() -> AiException.badRequest("AGENT_PRINCIPAL_NOT_FOUND",
                            "No identity nor application " + principal + " in this tenant")))
                    .flatMap(name -> AiCallers.current().flatMap(auth -> {
                        Instant now = this.clock.instant();
                        return this.repository.createPolicy(new AgentPolicy(UUID.randomUUID().toString(), tenant.getId(), principal,
                                explicitName == null ? name : explicitName, description, operations, projects, max, activeHours, approvals,
                                null, null, null, AiCallers.principalId(auth), now, now, compute));
                    }));
        }));
    }

    @Override
    public Mono<AgentPolicy> updatePolicy(Tenant tenant, String id, Map<String, Object> body) {
        return this.rbac.doIfPermission(tenant, onTenant(tenant, AGENT_ADMIN), Mono.defer(() -> policyOf(tenant, id).flatMap(p -> {
            AgentPolicy updated = new AgentPolicy(p.id(), p.tenantId(), p.principalId(),
                    body.containsKey("name") ? LlmAdminManager.requiredText(body, "name", 128) : p.name(),
                    body.containsKey("description") ? LlmAdminManager.optionalText(body, "description", 2000) : p.description(),
                    body.containsKey("allowed_operations") ? stringList(body, "allowed_operations") : p.allowedOperations(),
                    body.containsKey("allowed_projects") ? stringList(body, "allowed_projects") : p.allowedProjects(),
                    body.containsKey("max_requests_per_hour") ? LlmAdminManager.optionalInt(body, "max_requests_per_hour", 1, 1_000_000) : p.maxRequestsPerHour(),
                    body.containsKey("active_hours") ? hours(body) : p.activeHours(),
                    body.containsKey("approval_operations") ? stringList(body, "approval_operations") : p.approvalOperations(),
                    p.revoked(), p.revokedBy(), p.revokedReason(), p.createdBy(), p.created(), this.clock.instant(),
                    body.containsKey("compute_limits") ? computeLimits(body) : p.computeLimits());
            return this.repository.updatePolicy(updated);
        })));
    }

    @Override
    public Mono<Void> deletePolicy(Tenant tenant, String id) {
        return this.rbac.doIfPermission(tenant, onTenant(tenant, AGENT_ADMIN), Mono.defer(() -> this.repository.deletePolicy(tenant.getId(), id)
                .flatMap(deleted -> deleted ? Mono.<Void>empty()
                        : Mono.error(AiException.notFound("AGENT_POLICY_NOT_FOUND", "Policy " + id + " does not exist")))));
    }

    @Override
    public Mono<AgentPolicy> revoke(Tenant tenant, String id, Map<String, Object> body) {
        return this.rbac.doIfPermission(tenant, onTenant(tenant, AGENT_ADMIN), Mono.defer(() -> policyOf(tenant, id)
                .flatMap(p -> AiCallers.current().flatMap(auth -> {
                    Instant now = this.clock.instant();
                    String reason = LlmAdminManager.optionalText(body, "reason", 2000);
                    return this.repository.updatePolicy(new AgentPolicy(p.id(), p.tenantId(), p.principalId(), p.name(), p.description(),
                            p.allowedOperations(), p.allowedProjects(), p.maxRequestsPerHour(), p.activeHours(), p.approvalOperations(),
                            p.revoked() == null ? now : p.revoked(), AiCallers.principalId(auth), reason, p.createdBy(), p.created(), now, p.computeLimits()));
                }))));
    }

    @Override
    public Mono<AgentPolicy> restore(Tenant tenant, String id) {
        return this.rbac.doIfPermission(tenant, onTenant(tenant, AGENT_ADMIN), Mono.defer(() -> policyOf(tenant, id)
                .flatMap(p -> this.repository.updatePolicy(new AgentPolicy(p.id(), p.tenantId(), p.principalId(), p.name(), p.description(),
                        p.allowedOperations(), p.allowedProjects(), p.maxRequestsPerHour(), p.activeHours(), p.approvalOperations(),
                        null, null, null, p.createdBy(), p.created(), this.clock.instant(), p.computeLimits())))));
    }

    @Override
    public Flux<AgentSummary> findAgents(Tenant tenant) {
        Instant now = this.clock.instant();
        return this.rbac.doIfAnyPermissions(tenant, List.of(onTenant(tenant, AGENT_READ), onTenant(tenant, AGENT_ADMIN)), Flux.defer(() ->
                Mono.zip(this.repository.findPolicies(tenant.getId()).collectList(),
                                this.repository.findEvents(tenant.getId(), null, null, now.minus(Duration.ofHours(24)), 5000).collectList(),
                                this.repository.findApprovals(tenant.getId(), "pending", null, 1000).collectList())
                        .flatMapMany(t -> {
                            Map<String, AgentPolicy> policies = new LinkedHashMap<>();
                            t.getT1().forEach(p -> policies.put(p.principalId(), p));
                            Map<String, List<AgentEvent>> events = new LinkedHashMap<>();
                            t.getT2().forEach(e -> events.computeIfAbsent(e.principalId(), k -> new ArrayList<>()).add(e));
                            List<String> principals = new ArrayList<>(policies.keySet());
                            events.keySet().stream().filter(p -> !policies.containsKey(p)).forEach(principals::add);
                            Instant hour = now.minus(Duration.ofHours(1));
                            return Flux.fromIterable(principals).concatMap(principal -> {
                                List<AgentEvent> mine = events.getOrDefault(principal, List.of());
                                AgentPolicy policy = policies.get(principal);
                                long calls = mine.stream().filter(e -> e.created().isAfter(hour)).count();
                                long denied = mine.stream().filter(e -> e.created().isAfter(hour) && "denied".equals(e.outcome())).count();
                                long pending = t.getT3().stream().filter(a -> a.principalId().equals(principal)).count();
                                Instant last = mine.isEmpty() ? null : mine.getFirst().created();
                                return this.repository.principalName(tenant.getId(), principal)
                                        .defaultIfEmpty(policy != null ? policy.name() : principal)
                                        .map(name -> new AgentSummary(principal, name, policy, last, calls, denied, pending));
                            });
                        })));
    }

    // --- administration : validations --------------------------------------------------------------

    private Mono<Boolean> canOnApproval(Tenant tenant, String projectId, List<String> permissions) {
        List<Scope> scopes = new ArrayList<>();
        for (String permission : permissions) {
            scopes.add(onTenant(tenant, permission));
            if (projectId != null) {
                scopes.add(Scope.of("project", projectId, permission));
            }
        }
        return this.rbac.hasAnyPermissions(tenant, scopes);
    }

    @Override
    public Flux<AgentApproval> findApprovals(Tenant tenant, String status, String projectId) {
        return canOnApproval(tenant, projectId, List.of(APPROVAL_READ, APPROVAL_DECIDE, AGENT_ADMIN)).flatMapMany(ok -> ok
                ? this.repository.findApprovals(tenant.getId(), StringUtils.trimToNull(status), StringUtils.trimToNull(projectId), 500)
                : Flux.error(AiException.forbidden("UNAUTHORIZED", "You need /approval/read on the tenant or on the project")));
    }

    @Override
    public Mono<AgentApproval> findApproval(Tenant tenant, String id) {
        return AiCallers.current().flatMap(auth -> this.repository.findApproval(tenant.getId(), id)
                .filterWhen(a -> a.principalId().equals(AiCallers.principalId(auth)) ? Mono.just(true)
                        : canOnApproval(tenant, a.projectId(), List.of(APPROVAL_READ, APPROVAL_DECIDE, AGENT_ADMIN)))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("APPROVAL_NOT_FOUND", "Approval " + id + " does not exist"))));
    }

    /** Le corps figé d'une validation, en clair, pour qui la lit (l'approbateur doit voir ce qu'il valide). */
    @Override
    public String bodyOf(AgentApproval approval) {
        if (approval.bodySealed() == null) {
            return null;
        }
        String base64 = this.secrets.open(tenant(approval.tenantId()), sealKey(approval.id()), approval.bodySealed());
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    @Override
    public Mono<AgentApproval> decide(Tenant tenant, String id, boolean approve, Map<String, Object> body) {
        return AiCallers.current().flatMap(auth -> this.repository.findApproval(tenant.getId(), id)
                .filterWhen(a -> canOnApproval(tenant, a.projectId(), List.of(APPROVAL_READ, APPROVAL_DECIDE, AGENT_ADMIN)))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("APPROVAL_NOT_FOUND", "Approval " + id + " does not exist")))
                .flatMap(a -> canOnApproval(tenant, a.projectId(), List.of(APPROVAL_DECIDE)).flatMap(can -> {
                    if (!can) {
                        return Mono.error(AiException.forbidden("UNAUTHORIZED", "You need /approval/decide on the project or the tenant"));
                    }
                    if (!AiCallers.isHumanUser(auth)) {
                        return Mono.error(AiException.forbidden("APPROVER_MUST_BE_HUMAN", "Only a person signed in to the console decides an approval"));
                    }
                    Instant authTime = AiCallers.authTime(auth);
                    Instant now = this.clock.instant();
                    if (authTime == null || authTime.isBefore(now.minus(this.reauthentication))) {
                        return Mono.error(new AiException(401, "REAUTHENTICATION_REQUIRED",
                                "Sign in again (less than " + this.reauthentication.toMinutes() + " minutes ago) to decide an approval", null));
                    }
                    String user = AiCallers.principalId(auth);
                    if (user.equals(a.principalId())) {
                        return Mono.error(AiException.forbidden("APPROVER_IS_AGENT_OWNER", "An agent never approves its own action"));
                    }
                    String comment = LlmAdminManager.optionalText(body, "comment", 2000);
                    Mono<AgentPolicy> policy = a.policyId() == null ? Mono.empty() : this.repository.findPolicy(tenant.getId(), a.policyId());
                    return policy.map(p -> user.equals(p.createdBy())).defaultIfEmpty(false)
                            .zipWith(this.repository.ownsPrincipal(tenant.getId(), user, a.principalId()), (author, owner) -> author || owner)
                            .flatMap(conflict -> conflict
                                    ? Mono.<AgentApproval>error(AiException.forbidden("APPROVER_IS_AGENT_OWNER",
                                            "The author of the agent's policy, or an owner of its identity, cannot approve its actions"))
                                    : this.repository.transition(tenant.getId(), id, "pending", approve ? "approved" : "rejected", user, comment, now)
                                            .switchIfEmpty(Mono.error(() -> AiException.conflict("APPROVAL_NOT_PENDING",
                                                    "Approval " + id + " is no longer pending (decided, used or expired)"))));
                })));
    }

    // --- administration : fil des appels -------------------------------------------------------------

    private Mono<Boolean> canReadFeed(Tenant tenant, String projectId) {
        List<Scope> scopes = new ArrayList<>(List.of(onTenant(tenant, AGENT_READ), onTenant(tenant, AGENT_ADMIN), onTenant(tenant, AUDIT_READ)));
        if (projectId != null) {
            scopes.add(Scope.of("project", projectId, AGENT_READ));
        }
        return this.rbac.hasAnyPermissions(tenant, scopes);
    }

    @Override
    public Flux<AgentEvent> findEvents(Tenant tenant, String principalId, String projectId, Instant since, int limit) {
        Instant from = since == null ? this.clock.instant().minus(Duration.ofDays(7)) : since;
        int bounded = Math.max(1, Math.min(limit, 1000));
        return canReadFeed(tenant, projectId).flatMapMany(ok -> ok
                ? this.repository.findEvents(tenant.getId(), StringUtils.trimToNull(principalId), StringUtils.trimToNull(projectId), from, bounded)
                : Flux.error(AiException.forbidden("UNAUTHORIZED", "You need /agent/read on the tenant or on the project")));
    }

    @Override
    public Mono<Flux<AgentEvent>> stream(Tenant tenant, String projectId) {
        String project = StringUtils.trimToNull(projectId);
        return canReadFeed(tenant, project).flatMap(ok -> ok
                ? Mono.just(this.live.asFlux().filter(e -> e.tenantId().equals(tenant.getId()) && (project == null || project.equals(e.projectId()))))
                : Mono.error(AiException.forbidden("UNAUTHORIZED", "You need /agent/read on the tenant or on the project")));
    }
}
