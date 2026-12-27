package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.IdentityProviderTypes;
import graal.systems.iam.adapter.RemoteIdentityProviderRegistryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.iam.port.IdentityProviderManagerInputPort;
import graal.systems.jdbc.cluster.LeaderElection;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ADR 0129 (2026-12-17): the identity providers of tenants DECLARED in the deployment
 * (chart's {@code api.declaredIdentityProviders} → {@code GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS}, a JSON list).
 * Until now a provider could only be created through {@code POST /api/v1/identity-providers} with an
 * administrator token: a manual action, outside git.
 *
 * <pre>
 * [{"tenant": "diametral", "name": "SSO Diametral", "type": "keycloak-oidc", "clientId": "graal-data",
 *   "discoveryUrl": "https://sso.example/realms/platform/.well-known/openid-configuration",
 *   "defaultScope": "openid email profile", "autoRedirect": true, "linkExistingAccountsByEmail": true}]
 * </pre>
 *
 * <p>The LEADER replica runs a pass at startup then every {@code interval}. For each entry, the tenant's
 * provider
 * ({@code tenant}: id, failing that name) carrying this {@code name} is created if missing, and its
 * configuration (client id, {@code metadata.discovery_url}, {@code metadata.default_scope},
 * {@code metadata.auto_redirect}) reconciled if it differs — THROUGH THE SAME PATH AS THE API
 * ({@link IdentityProviderManagerInputPort}: Keycloak then the database, same shape checks, same rule "only one
 * automatic redirect per tenant"), under the system identity. Nothing is written when everything conforms.
 * <strong>Nothing is ever deleted</strong>: neither a provider created by hand (Diametral's Entra), nor a
 * provider whose entry has been removed from the list.</p>
 *
 * <p>A declared provider is changed here only: the API refuses {@code PATCH} and {@code DELETE} on it, and its name to
 * any other one ({@code IDENTITY_PROVIDER_DECLARED}). What keeps the pass from working under that name, a provider of
 * another type or several of the declared one, can be deleted through the API. The pass removes the endpoints nobody
 * declared BEFORE it switches any linking on (an entry whose update fails is not linked).</p>
 *
 * <p><strong>No secret goes through the chart values.</strong> Only the types {@code keycloak-oidc} and
 * {@code oidc} are admitted, for a PUBLIC client of the upstream SSO (PKCE S256): the Keycloak broker requires a
 * {@code client_secret}, it receives {@value #PUBLIC_CLIENT_SECRET}, which a public client ignores. An entry
 * carrying a
 * secret, or of another type (SAML, social, LDAP: all require a real secret or a certificate), is ignored with a
 * WARN. The secret of an EXISTING provider is never rewritten.</p>
 *
 * <p>{@code autoRedirect: true} (ADR 0128): if ANOTHER provider of the tenant already redirects automatically, a
 * WARN,
 * and the setting is not forced (the provider is created or reconciled without it).</p>
 *
 * <p>{@code linkExistingAccountsByEmail: true}: the existing accounts of the realm are linked by address on
 * first
 * sign-in ({@code trustEmail} and flow {@code graal-trusted-broker-login}, see
 * {@code KeycloakTrustedBrokerLogin}). This is an account takeover on any provider: safe ONLY because
 * the entry is in git (human review) and the upstream SSO verifies addresses. Never reachable through the public
 * API. An entry switched to {@code false} loses the linking on the next round; a removed one too, as long as the
 * tenant
 * keeps another entry (a tenant without an entry is no longer visited: switch to {@code false} first).</p>
 *
 * <p>Tenant not found: a WARN, the others continue. A failing entry does not prevent the following ones;
 * Keycloak absent: a WARN, the next round retries.</p>
 */
@Slf4j
@Component
public class DeclaredIdentityProviders implements SmartLifecycle {

    /** The {@code client_secret} set on a PUBLIC client: Keycloak requires one, a public client ignores it. */
    public static final String PUBLIC_CLIENT_SECRET = "public-client-no-secret";
    static final Set<String> TYPES = Set.of(IdentityProviderTypes.KEYCLOAK_OIDC, IdentityProviderTypes.OIDC);
    static final Set<String> FIELDS = Set.of("tenant", "name", "type", "clientId", "discoveryUrl", "defaultScope", "autoRedirect",
            "linkExistingAccountsByEmail");
    /**
     * What redirects a sign-in and is never declared: they override the discovery document, so they have no place on a
     * declared provider.
     */
    static final List<String> UNDECLARED_ENDPOINTS = List.of("authorization_url", "token_url", "issuer", "jwks_url",
            "userinfo_url", "logout_url");
    static final String DESCRIPTION = "Declared by the operator (api.declaredIdentityProviders, ADR 0129)";

    /** An entry of the list, validated. */
    public record Declared(String tenant, String name, String type, String clientId, String discoveryUrl, String defaultScope,
                           boolean autoRedirect, boolean linkExistingAccountsByEmail) {
    }

    private final IdentityProviderManagerInputPort identityProviders;
    private final RemoteIdentityProviderRegistryAdapter keycloak;
    private final TenantRegistryAdapter tenants;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final List<Declared> declared;
    private final Duration interval;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public DeclaredIdentityProviders(IdentityProviderManagerInputPort identityProviders, RemoteIdentityProviderRegistryAdapter keycloak,
                                     TenantRegistryAdapter tenants, ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                                     DeclaredIdentityProviderList declared,
                                     @Value("${graal.iam.declared-identity-providers-interval:PT5M}") Duration interval,
                                     @Value("${keycloak.issuers:}") String issuers) {
        this(identityProviders, keycloak, tenants, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory,
                declared.entries(), interval, issuers);
    }

    public DeclaredIdentityProviders(IdentityProviderManagerInputPort identityProviders, RemoteIdentityProviderRegistryAdapter keycloak,
                                     TenantRegistryAdapter tenants, LeaderElection leadership, InstantFactory instantFactory,
                                     List<Declared> declared, Duration interval, String issuers) {
        this.identityProviders = identityProviders;
        this.keycloak = keycloak;
        this.tenants = tenants;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.declared = List.copyOf(declared);
        this.interval = interval;
        this.issuers = issuers;
    }

    // ── The list ────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * The JSON list of the deployment, invalid entries discarded (WARN naming the entry, NEVER its whole value: it
     * could carry a secret pasted by mistake). Empty or unreadable: no entry (startup does not break).
     */
    public static List<Declared> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JsonMapper.builder().build().readTree(json);
        } catch (RuntimeException e) {
            log.warn("graal.iam.declared-identity-providers: unreadable JSON ({}) — no provider declared", e.getClass().getSimpleName());
            return List.of();
        }
        if (!root.isArray()) {
            log.warn("graal.iam.declared-identity-providers: a LIST is expected — no provider declared");
            return List.of();
        }
        List<Declared> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int index = 0;
        for (JsonNode node : root) {
            String where = "graal.iam.declared-identity-providers[" + index++ + "]";
            String problem = problem(node);
            if (problem != null) {
                log.warn("{} ignored: {}", where, problem);
                continue;
            }
            Declared entry = new Declared(text(node, "tenant"), text(node, "name"), text(node, "type"), text(node, "clientId"),
                    text(node, "discoveryUrl"), text(node, "defaultScope"), node.path("autoRedirect").asBoolean(false),
                    node.path("linkExistingAccountsByEmail").asBoolean(false));
            java.util.Optional<String> shape = IdentityProviderTypes.problem(create(entry, false));
            if (shape.isPresent()) {
                log.warn("{} ({} / {}) ignored: {}", where, entry.tenant(), entry.name(), shape.get());
                continue;
            }
            if (!seen.add(entry.tenant() + "\u0000" + entry.name())) {
                log.warn("{} ({} / {}) ignored: already declared above", where, entry.tenant(), entry.name());
                continue;
            }
            entries.add(entry);
        }
        return entries;
    }

    private static String problem(JsonNode node) {
        if (!node.isObject()) {
            return "an object is expected";
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String key = field.getKey();
            if (key.toLowerCase(java.util.Locale.ROOT).replace("_", "").contains("secret")) {
                return "no secret goes through the chart values (" + key + "): only a PUBLIC client can be declared";
            }
            if (!FIELDS.contains(key)) {
                return "unknown field " + key + " (allowed: " + String.join(", ", FIELDS.stream().sorted().toList()) + ")";
            }
        }
        for (String required : List.of("tenant", "name", "type", "clientId", "discoveryUrl")) {
            if (text(node, required) == null) {
                return required + " is required";
            }
        }
        if (!TYPES.contains(text(node, "type"))) {
            return "type " + text(node, "type") + " cannot be declared (allowed: keycloak-oidc, oidc — the others require a real secret)";
        }
        for (String flag : List.of("autoRedirect", "linkExistingAccountsByEmail")) {
            if (node.has(flag) && !node.get(flag).isBoolean()) {
                return flag + " must be true or false";
            }
        }
        return null;
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull() || !value.isValueNode()) {
            return null;
        }
        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }

    /** The provider to create for {@code entry} ({@code redirect}: the automatic redirect actually set). */
    static IdentityProvider create(Declared entry, boolean redirect) {
        IdentityProvider provider = new IdentityProvider();
        provider.setType(entry.type());
        provider.setName(entry.name());
        provider.setClientId(entry.clientId());
        provider.setClientSecret(PUBLIC_CLIENT_SECRET);
        provider.setDescription(DESCRIPTION);
        Metadata metadata = new Metadata();
        metadata.set("discovery_url", entry.discoveryUrl());
        if (entry.defaultScope() != null) {
            metadata.set("default_scope", entry.defaultScope());
        }
        if (redirect) {
            metadata.set(IdentityProviderTypes.AUTO_REDIRECT, true);
        }
        provider.setMetadata(metadata);
        return provider;
    }

    public List<Declared> declared() {
        return this.declared;
    }

    // ── The reconciliation ───────────────────────────────────────────────────────────────────────────────────

    /** What an entry yielded: the id of the reconciled provider (null if the entry designated nothing), the changes. */
    record Outcome(String id, List<String> changes) {
    }

    /** A pass (leader only). Returns the changes made; empty when everything conforms. */
    public Mono<List<String>> reconcile() {
        if (this.declared.isEmpty() || !this.leadership.isLeader()) {
            return Mono.just(List.of());
        }
        Map<String, List<Declared>> byTenant = new LinkedHashMap<>();
        this.declared.forEach(entry -> byTenant.computeIfAbsent(entry.tenant(), t -> new ArrayList<>()).add(entry));
        return Flux.fromIterable(byTenant.entrySet())
                .concatMap(group -> resolve(group.getKey())
                        .flatMap(tenant -> SystemAuthentications.runAsSystem(reconcileTenant(tenant, group.getValue()), tenant.getId(), this.issuers))
                        .switchIfEmpty(Mono.fromSupplier(() -> {
                            log.warn("declared identity providers: tenant {} not found — {} entry(ies) pending", group.getKey(),
                                    group.getValue().size());
                            return List.<String>of();
                        }))
                        .onErrorResume(e -> {
                            log.warn("declared identity providers of tenant {}: not reconciled this round ({})", group.getKey(), e.toString());
                            return Mono.just(List.of());
                        }))
                .collectList()
                .map(lists -> {
                    List<String> changes = lists.stream().flatMap(List::stream).toList();
                    changes.forEach(c -> log.info("declared identity provider: {}", c));
                    return changes;
                });
    }

    /** The tenant by its id, failing that by its (unique) name. */
    private Mono<Tenant> resolve(String reference) {
        return this.tenants.findTenantById(reference)
                .switchIfEmpty(Mono.defer(() -> this.tenants.findTenants().filter(t -> reference.equals(t.getName())).next()));
    }

    private Mono<List<String>> reconcileTenant(Tenant tenant, List<Declared> entries) {
        List<String> changes = Collections.synchronizedList(new ArrayList<>());
        Set<String> linked = Collections.synchronizedSet(new LinkedHashSet<>());
        boolean[] complete = {true};
        return Flux.fromIterable(entries)
                .concatMap(entry -> reconcileEntry(tenant, entry)
                        .doOnNext(outcome -> {
                            outcome.changes().forEach(c -> changes.add(tenant.getId() + " / " + entry.name() + ": " + c));
                            if (entry.linkExistingAccountsByEmail() && outcome.id() != null) {
                                linked.add(outcome.id());
                            }
                        })
                        .onErrorResume(e -> {
                            // A linking entry failed: it is not known which provider it designates — no linking
                            // is removed this round (removal is the safe direction, but not on a transient error).
                            if (entry.linkExistingAccountsByEmail()) {
                                complete[0] = false;
                            }
                            log.warn("declared identity provider {} / {}: not reconciled this round ({})", tenant.getId(), entry.name(), e.toString());
                            return Mono.empty();
                        }), 1)
                .then(Mono.defer(() -> this.keycloak.convergeEmailLinking(tenant, Set.copyOf(linked), complete[0])))
                .map(done -> {
                    done.forEach(c -> changes.add(tenant.getId() + ": " + c));
                    return List.copyOf(changes);
                })
                .onErrorResume(e -> {
                    log.warn("address-based linking of tenant {}: not reconciled this round ({})", tenant.getId(), e.toString());
                    return Mono.just(List.copyOf(changes));
                });
    }

    Mono<Outcome> reconcileEntry(Tenant tenant, Declared entry) {
        return this.identityProviders.findIdentityProviders(tenant).collectList().flatMap(all -> {
            List<IdentityProvider> named = all.stream().filter(p -> entry.name().equals(p.getName())).toList();
            if (named.size() > 1) {
                log.warn("declared identity provider {} / {}: {} providers carry this name — none is touched", tenant.getId(),
                        entry.name(), named.size());
                return Mono.just(new Outcome(null, List.of()));
            }
            IdentityProvider current = named.isEmpty() ? null : named.get(0);
            java.util.Optional<IdentityProvider> otherRedirect = all.stream()
                    .filter(p -> p != current && IdentityProviderTypes.autoRedirect(p)).findFirst();
            if (current == null) {
                boolean redirect = entry.autoRedirect() && otherRedirect.isEmpty();
                if (entry.autoRedirect() && !redirect) {
                    warnRedirect(tenant, entry, otherRedirect.get());
                }
                return this.identityProviders.createIdentityProvider(tenant, create(entry, redirect))
                        .map(created -> new Outcome(created.getId(), List.of("created (" + created.getId() + ")"
                                + (redirect ? ", automatic redirect" : ""))));
            }
            if (!Objects.equals(current.getType(), entry.type())) {
                log.warn("declared identity provider {} / {}: the existing provider is of type {}, not {} — not touched "
                        + "(a type cannot be changed in place)", tenant.getId(), entry.name(), current.getType(), entry.type());
                return Mono.just(new Outcome(null, List.of()));
            }
            List<String> differences = new ArrayList<>();
            IdentityProvider wanted = copy(current);
            if (!Objects.equals(current.getClientId(), entry.clientId())) {
                wanted.setClientId(entry.clientId());
                differences.add("client_id");
            }
            Map<String, Object> metadata = wanted.getMetadata().any();
            if (!Objects.equals(IdentityProviderTypes.config(current, "discovery_url").orElse(null), entry.discoveryUrl())) {
                metadata.put("discovery_url", entry.discoveryUrl());
                differences.add("discovery_url");
            }
            for (String endpoint : UNDECLARED_ENDPOINTS) {
                if (metadata.containsKey(endpoint)) {
                    metadata.remove(endpoint);
                    differences.add(endpoint + " removed");
                }
            }
            if (entry.defaultScope() != null
                    && !Objects.equals(IdentityProviderTypes.config(current, "default_scope").orElse(null), entry.defaultScope())) {
                metadata.put("default_scope", entry.defaultScope());
                differences.add("default_scope");
            }
            boolean redirectNow = IdentityProviderTypes.autoRedirect(current);
            if (entry.autoRedirect() != redirectNow) {
                if (entry.autoRedirect() && otherRedirect.isPresent()) {
                    warnRedirect(tenant, entry, otherRedirect.get());
                } else {
                    metadata.put(IdentityProviderTypes.AUTO_REDIRECT, entry.autoRedirect());
                    differences.add(IdentityProviderTypes.AUTO_REDIRECT + "=" + entry.autoRedirect());
                }
            }
            if (differences.isEmpty()) {
                return Mono.just(new Outcome(current.getId(), List.of()));
            }
            wanted.setUpdated(this.instantFactory.now());
            return this.identityProviders.updateIdentityProvider(tenant, current, wanted)
                    .map(updated -> new Outcome(current.getId(), List.of("reconciled (" + String.join(", ", differences) + ")")));
        });
    }

    private static void warnRedirect(Tenant tenant, Declared entry, IdentityProvider other) {
        log.warn("declared identity provider {} / {}: autoRedirect NOT set — {} ({}) already redirects automatically, only one per tenant "
                + "(ADR 0128); disable its own first", tenant.getId(), entry.name(), other.getName(), other.getId());
    }

    /** A detached copy: the provider read remains the "before" of the PATCH. The existing secret is KEPT as is. */
    private static IdentityProvider copy(IdentityProvider source) {
        IdentityProvider copy = new IdentityProvider();
        copy.setId(source.getId());
        copy.setTenantId(source.getTenantId());
        copy.setType(source.getType());
        copy.setName(source.getName());
        copy.setClientId(source.getClientId());
        copy.setClientSecret(source.getClientSecret());
        copy.setDescription(source.getDescription());
        copy.setCreated(source.getCreated());
        copy.setUpdated(source.getUpdated());
        Metadata metadata = new Metadata();
        if (source.getMetadata() != null && source.getMetadata().any() != null) {
            new HashMap<>(source.getMetadata().any()).forEach(metadata::set);
        }
        copy.setMetadata(metadata);
        return copy;
    }

    // ── The loop ────────────────────────────────────────────────────────────────────────────────────────────

    boolean active() {
        return !this.declared.isEmpty() && this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    @Override
    public void start() {
        if (this.declared.isEmpty()) {
            return;
        }
        if (!active()) {
            log.info("declared identity providers: disabled (graal.iam.declared-identity-providers-interval={})", this.interval);
            return;
        }
        log.info("declared identity providers: {} entry(ies), reconciled every {} (leader only)", this.declared.size(), this.interval);
        Duration first = this.interval.compareTo(Duration.ofSeconds(30)) < 0 ? this.interval : Duration.ofSeconds(30);
        this.loop = Flux.interval(first, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcile()
                        .onErrorResume(e -> {
                            log.warn("declared identity providers: pass impossible this round ({})", e.toString());
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
