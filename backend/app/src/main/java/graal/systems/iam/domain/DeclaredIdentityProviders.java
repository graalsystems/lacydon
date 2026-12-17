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
 * ADR 0129 (2026-12-17) : les fournisseurs d'identité des locataires DÉCLARÉS dans le déploiement
 * ({@code api.declaredIdentityProviders} du chart → {@code GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS}, une liste JSON).
 * Jusqu'ici un fournisseur ne se créait que par {@code POST /api/v1/identity-providers} avec un jeton
 * d'administrateur : un geste manuel, hors de git.
 *
 * <pre>
 * [{"tenant": "diametral", "name": "SSO Diametral", "type": "keycloak-oidc", "clientId": "graal-data",
 *   "discoveryUrl": "https://sso.example/realms/platform/.well-known/openid-configuration",
 *   "defaultScope": "openid email profile", "autoRedirect": true, "linkExistingAccountsByEmail": true}]
 * </pre>
 *
 * <p>La réplique LEADER passe au démarrage puis toutes les {@code interval}. Pour chaque entrée, le fournisseur du
 * locataire ({@code tenant} : identifiant, ou à défaut nom) qui porte ce {@code name} est créé s'il manque, et sa
 * configuration (identifiant client, {@code metadata.discovery_url}, {@code metadata.default_scope},
 * {@code metadata.auto_redirect}) rapprochée si elle diffère — PAR LE MÊME CHEMIN QUE L'API
 * ({@link IdentityProviderManagerInputPort} : Keycloak puis la base, mêmes contrôles de forme, même règle « un seul
 * renvoi d'office par locataire »), sous l'identité système. Rien n'est écrit quand tout est conforme.
 * <strong>Rien n'est jamais supprimé</strong> : ni un fournisseur créé à la main (l'Entra de Diametral), ni un
 * fournisseur dont l'entrée a été retirée de la liste.</p>
 *
 * <p><strong>Aucun secret ne passe par les valeurs du chart.</strong> Seuls les types {@code keycloak-oidc} et
 * {@code oidc} sont admis, pour un client PUBLIC du SSO amont (PKCE S256) : le courtier de Keycloak exige un
 * {@code client_secret}, il reçoit {@value #PUBLIC_CLIENT_SECRET}, qu'un client public ignore. Une entrée qui porte un
 * secret, ou d'un autre type (SAML, social, LDAP : tous exigent un vrai secret ou un certificat), est ignorée avec un
 * WARN. Le secret d'un fournisseur EXISTANT n'est jamais réécrit.</p>
 *
 * <p>{@code autoRedirect: true} (ADR 0128) : si un AUTRE fournisseur du locataire renvoie déjà d'office, un WARN, et
 * le réglage n'est pas forcé (le fournisseur est créé ou rapproché sans lui).</p>
 *
 * <p>{@code linkExistingAccountsByEmail: true} : les comptes existants du realm sont reliés par adresse au premier
 * passage ({@code trustEmail} et flux {@code graal-trusted-broker-login}, voir
 * {@code KeycloakTrustedBrokerLogin}). C'est une prise de compte sur un fournisseur quelconque : sûr SEULEMENT parce
 * que l'entrée est dans git (revue humaine) et que le SSO amont vérifie les adresses. Jamais atteignable par l'API
 * publique. Une entrée passée à {@code false} perd la liaison au tour suivant ; retirée aussi, tant que le locataire
 * garde une autre entrée (un locataire sans entrée n'est plus visité : passer d'abord à {@code false}).</p>
 *
 * <p>Locataire introuvable : un WARN, les autres continuent. Une entrée en échec n'empêche pas les suivantes ;
 * Keycloak absent : un WARN, le tour suivant réessaie.</p>
 */
@Slf4j
@Component
public class DeclaredIdentityProviders implements SmartLifecycle {

    /** Le {@code client_secret} posé sur un client PUBLIC : Keycloak en exige un, un client public l'ignore. */
    public static final String PUBLIC_CLIENT_SECRET = "public-client-no-secret";
    static final Set<String> TYPES = Set.of(IdentityProviderTypes.KEYCLOAK_OIDC, IdentityProviderTypes.OIDC);
    static final Set<String> FIELDS = Set.of("tenant", "name", "type", "clientId", "discoveryUrl", "defaultScope", "autoRedirect",
            "linkExistingAccountsByEmail");
    static final String DESCRIPTION = "Déclaré par l'exploitant (api.declaredIdentityProviders, ADR 0129)";

    /** Une entrée de la liste, validée. */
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
                                     @Value("${graal.iam.declared-identity-providers:}") String declared,
                                     @Value("${graal.iam.declared-identity-providers-interval:PT5M}") Duration interval,
                                     @Value("${keycloak.issuers:}") String issuers) {
        this(identityProviders, keycloak, tenants, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory,
                parse(declared), interval, issuers);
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

    // ── La liste ────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * La liste JSON du déploiement, entrées invalides écartées (WARN nommant l'entrée, JAMAIS sa valeur entière : elle
     * pourrait porter un secret collé par erreur). Vide ou illisible : aucune entrée (le démarrage ne casse pas).
     */
    public static List<Declared> parse(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode root;
        try {
            root = JsonMapper.builder().build().readTree(json);
        } catch (RuntimeException e) {
            log.warn("graal.iam.declared-identity-providers : JSON illisible ({}) — aucun fournisseur déclaré", e.getClass().getSimpleName());
            return List.of();
        }
        if (!root.isArray()) {
            log.warn("graal.iam.declared-identity-providers : une LISTE est attendue — aucun fournisseur déclaré");
            return List.of();
        }
        List<Declared> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int index = 0;
        for (JsonNode node : root) {
            String where = "graal.iam.declared-identity-providers[" + index++ + "]";
            String problem = problem(node);
            if (problem != null) {
                log.warn("{} ignorée : {}", where, problem);
                continue;
            }
            Declared entry = new Declared(text(node, "tenant"), text(node, "name"), text(node, "type"), text(node, "clientId"),
                    text(node, "discoveryUrl"), text(node, "defaultScope"), node.path("autoRedirect").asBoolean(false),
                    node.path("linkExistingAccountsByEmail").asBoolean(false));
            java.util.Optional<String> shape = IdentityProviderTypes.problem(create(entry, false));
            if (shape.isPresent()) {
                log.warn("{} ({} / {}) ignorée : {}", where, entry.tenant(), entry.name(), shape.get());
                continue;
            }
            if (!seen.add(entry.tenant() + "\u0000" + entry.name())) {
                log.warn("{} ({} / {}) ignorée : déjà déclarée plus haut", where, entry.tenant(), entry.name());
                continue;
            }
            entries.add(entry);
        }
        return entries;
    }

    private static String problem(JsonNode node) {
        if (!node.isObject()) {
            return "un objet est attendu";
        }
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String key = field.getKey();
            if (key.toLowerCase(java.util.Locale.ROOT).replace("_", "").contains("secret")) {
                return "aucun secret ne passe par les valeurs du chart (" + key + ") : seul un client PUBLIC est déclarable";
            }
            if (!FIELDS.contains(key)) {
                return "champ inconnu " + key + " (admis : " + String.join(", ", FIELDS.stream().sorted().toList()) + ")";
            }
        }
        for (String required : List.of("tenant", "name", "type", "clientId", "discoveryUrl")) {
            if (text(node, required) == null) {
                return required + " est requis";
            }
        }
        if (!TYPES.contains(text(node, "type"))) {
            return "type " + text(node, "type") + " non déclarable (admis : keycloak-oidc, oidc — les autres exigent un vrai secret)";
        }
        for (String flag : List.of("autoRedirect", "linkExistingAccountsByEmail")) {
            if (node.has(flag) && !node.get(flag).isBoolean()) {
                return flag + " vaut true ou false";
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

    /** Le fournisseur à créer pour {@code entry} ({@code redirect} : le renvoi d'office effectivement posé). */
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

    // ── La réconciliation ───────────────────────────────────────────────────────────────────────────────────

    /** Ce qu'une entrée a donné : l'id du fournisseur rapproché (nul si l'entrée n'a rien désigné), les changements. */
    record Outcome(String id, List<String> changes) {
    }

    /** Un passage (leader seulement). Rend les changements faits ; vide quand tout est conforme. */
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
                            log.warn("fournisseurs d'identité déclarés : locataire {} introuvable — {} entrée(s) en attente", group.getKey(),
                                    group.getValue().size());
                            return List.<String>of();
                        }))
                        .onErrorResume(e -> {
                            log.warn("fournisseurs d'identité déclarés du locataire {} : non rapprochés ce tour-ci ({})", group.getKey(), e.toString());
                            return Mono.just(List.of());
                        }))
                .collectList()
                .map(lists -> {
                    List<String> changes = lists.stream().flatMap(List::stream).toList();
                    changes.forEach(c -> log.info("fournisseur d'identité déclaré : {}", c));
                    return changes;
                });
    }

    /** Le locataire par son identifiant, à défaut par son nom (unique). */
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
                            outcome.changes().forEach(c -> changes.add(tenant.getId() + " / " + entry.name() + " : " + c));
                            if (entry.linkExistingAccountsByEmail() && outcome.id() != null) {
                                linked.add(outcome.id());
                            }
                        })
                        .onErrorResume(e -> {
                            // Une entrée liante en échec : on ne sait pas quel fournisseur elle désigne — aucune liaison
                            // n'est retirée ce tour-ci (le retrait est le sens sûr, mais pas sur une erreur passagère).
                            if (entry.linkExistingAccountsByEmail()) {
                                complete[0] = false;
                            }
                            log.warn("fournisseur d'identité déclaré {} / {} : non rapproché ce tour-ci ({})", tenant.getId(), entry.name(), e.toString());
                            return Mono.empty();
                        }), 1)
                .then(Mono.defer(() -> this.keycloak.convergeEmailLinking(tenant, Set.copyOf(linked), complete[0])))
                .map(done -> {
                    done.forEach(c -> changes.add(tenant.getId() + " : " + c));
                    return List.copyOf(changes);
                })
                .onErrorResume(e -> {
                    log.warn("liaison par adresse du locataire {} : non rapprochée ce tour-ci ({})", tenant.getId(), e.toString());
                    return Mono.just(List.copyOf(changes));
                });
    }

    Mono<Outcome> reconcileEntry(Tenant tenant, Declared entry) {
        return this.identityProviders.findIdentityProviders(tenant).collectList().flatMap(all -> {
            List<IdentityProvider> named = all.stream().filter(p -> entry.name().equals(p.getName())).toList();
            if (named.size() > 1) {
                log.warn("fournisseur d'identité déclaré {} / {} : {} fournisseurs portent ce nom — aucun n'est touché", tenant.getId(),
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
                        .map(created -> new Outcome(created.getId(), List.of("créé (" + created.getId() + ")"
                                + (redirect ? ", renvoi d'office" : ""))));
            }
            if (!Objects.equals(current.getType(), entry.type())) {
                log.warn("fournisseur d'identité déclaré {} / {} : le fournisseur existant est de type {}, pas {} — non touché "
                        + "(un type ne se change pas en place)", tenant.getId(), entry.name(), current.getType(), entry.type());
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
                    .map(updated -> new Outcome(current.getId(), List.of("rapproché (" + String.join(", ", differences) + ")")));
        });
    }

    private static void warnRedirect(Tenant tenant, Declared entry, IdentityProvider other) {
        log.warn("fournisseur d'identité déclaré {} / {} : autoRedirect NON posé — {} ({}) renvoie déjà d'office, un seul par locataire "
                + "(ADR 0128) ; couper d'abord le sien", tenant.getId(), entry.name(), other.getName(), other.getId());
    }

    /** Une copie détachée : le fournisseur lu reste l'« avant » du PATCH. Le secret existant est GARDÉ tel quel. */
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

    // ── La boucle ───────────────────────────────────────────────────────────────────────────────────────────

    boolean active() {
        return !this.declared.isEmpty() && this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    @Override
    public void start() {
        if (this.declared.isEmpty()) {
            return;
        }
        if (!active()) {
            log.info("fournisseurs d'identité déclarés : coupés (graal.iam.declared-identity-providers-interval={})", this.interval);
            return;
        }
        log.info("fournisseurs d'identité déclarés : {} entrée(s), rapprochées toutes les {} (leader seulement)", this.declared.size(), this.interval);
        Duration first = this.interval.compareTo(Duration.ofSeconds(30)) < 0 ? this.interval : Duration.ofSeconds(30);
        this.loop = Flux.interval(first, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcile()
                        .onErrorResume(e -> {
                            log.warn("fournisseurs d'identité déclarés : passage impossible ce tour-ci ({})", e.toString());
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
