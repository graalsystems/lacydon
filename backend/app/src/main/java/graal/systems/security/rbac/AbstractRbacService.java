package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.*;
import graal.systems.security.audit.AuditTrail;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.util.Assert;
import org.springframework.util.ClassUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j(topic = "audit")
public abstract class AbstractRbacService implements RbacService {

    /**
     * Type de principal d'un jeton machine : une ligne {@code s_iam.role_assignment} dont
     * {@code principal_type = 'client'} et {@code principal_id} = le {@code clientId} Keycloak
     * (qui est aussi l'identifiant de l'« Application graal », cf.
     * {@code KeycloakRemoteApplicationRegistryAdapter#mapToClientRepresentation}).
     */
    public static final String PRINCIPAL_TYPE_CLIENT = "client";

    public static final String PRINCIPAL_TYPE_USER = "user";

    /** Affectation portee par un groupe : evaluee pour chacun de ses membres (R2.1). */
    public static final String PRINCIPAL_TYPE_GROUP = "group";

    /**
     * Les groupes dont l'utilisateur est membre. Par defaut aucun ; {@code LocalRbacServiceImpl}
     * les lit dans {@code s_iam.group_member}.
     */
    protected Flux<String> groupsOf(Tenant tenant, String userId) {
        return Flux.empty();
    }

    /**
     * Role realm exige sur les jetons <strong>machine</strong> du realm plateforme ({@code admin})
     * pour qu'ils soient traites comme des appels internes omnipotents. Vide = aucun role exige
     * (comportement du legacy). Contrat du realm : {@code dev/keycloak/README.md} §3.
     */
    @Setter
    @Value("${graal.security.rbac.admin-realm-role:platform-admin}")
    private String adminRealmRole = "platform-admin";

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, String resourceType, String resourceId, String permission, Mono<T> mono) {
        return hasPermission(tenant, resourceType, resourceId, permission).flatMap(returnOrError(mono, Scope.of(resourceType, resourceId, permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, Mono<T> mono) {
        return hasPermission(tenant, scope).flatMap(returnOrError(mono, scope));
    }

    @Override
    public <T> Flux<T> doIfPermission(Tenant tenant, Scope scope, Flux<T> flux) {
        return hasPermission(tenant, scope).flatMapMany(returnOrError(flux, scope));
    }

    @Override
    public <T> Flux<T> doIfPermission(Tenant tenant, String resourceType, String resourceId, String permission, Flux<T> flux) {
        return hasPermission(tenant, resourceType, resourceId, permission).flatMapMany(returnOrError(flux, Scope.of(resourceType, resourceId, permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Object target, String permission, Mono<T> mono) {
        Tuple2<String, String> t2 = extractTypeAndId(target);
        return hasPermission(tenant, target, permission).flatMap(returnOrError(mono, Scope.of(t2.getT1(), t2.getT2(), permission)));
    }

    @Override
    public <T> Mono<T> doIfPermission(Tenant tenant, Scope scope, String principalType, String principalId, Mono<T> mono) {
        return hasPermission(tenant, scope, principalType, principalId).flatMap(returnOrError(mono, scope));
    }

    @Override
    public <T> Mono<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono) {
        return hasAnyPermissions(tenant, scopes)
                .flatMap(returnOrError(mono, scopes));
    }

    @Override
    public <T> Flux<T> doIfAnyPermissions(Tenant tenant, List<Scope> scopes, Flux<T> flux) {
        return hasAnyPermissions(tenant, scopes)
                .flatMapMany(returnOrError(flux, scopes));
    }

    @Override
    public <T> Mono<T> doIfAllPermissions(Tenant tenant, List<Scope> scopes, Mono<T> mono) {
        return Flux.fromIterable(scopes)
                .flatMap(s -> hasPermission(tenant, s))
                .all(r -> r)
                .flatMap(returnOrError(mono, scopes));
    }

    private <T> Function<Boolean, Flux<? extends T>> returnOrError(Flux<T> flux, Scope scope) {
        return returnOrError(flux, List.of(scope));
    }

    private <T> Function<Boolean, Mono<? extends T>> returnOrError(Mono<T> mono, Scope scope) {
        return returnOrError(mono, List.of(scope));
    }

    /**
     * Les droits manquants, en clair, dans le message du 400.
     *
     * <p>Le {@code joining()} etait <strong>sans separateur</strong> : deux droits sortaient collos
     * l'un a l'autre — {@code « /run/create on project 30070f44…/run/create on job 76a8339c… »} —
     * et on lisait un seul droit sur une ressource au nom absurde. Le message annonce « at one of
     * the following action » : il faut pouvoir les compter.</p>
     */
    static String describe(List<Scope> scopes) {
        return scopes.stream()
                .map(scope -> "%s on %s %s".formatted(scope.getPermission(), scope.getType(), scope.getId()))
                .collect(Collectors.joining(", "));
    }

    private <T> Function<Boolean, Mono<? extends T>> returnOrError(Mono<T> mono, List<Scope> scopes) {
        // R2.4 : le refus est note dans le journal d'audit de la requete (AuditTrail) avant l'erreur.
        return b -> b ? mono : AuditTrail.markDenied(scopes)
                .then(Mono.<T>error(SharedErrorCodes.UNAUTHORIZED.wrapAsException(describe(scopes))));
    }

    private <T> Function<Boolean, Flux<? extends T>> returnOrError(Flux<T> flux, List<Scope> scopes) {
        return b -> b ? flux : AuditTrail.markDenied(scopes)
                .thenMany(Flux.<T>error(SharedErrorCodes.UNAUTHORIZED.wrapAsException(describe(scopes))));
    }

    @Override
    public Mono<Void> assignForCurrentUser(Tenant tenant, String roleId, String resourceType, String resourceId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    String principalType = principalType(authentication);
                    String principalId = principalId(authentication);
                    if (principalId == null) {
                        // Jeton sans sujet identifiable : rien a qui affecter le role. Avant le
                        // correctif RBAC, cette ligne levait un NPE sur getUser() pour tout jeton
                        // machine (type CLIENT, user == null).
                        log.warn("Can not assign role {} on {}/{}: no identifiable principal", roleId, resourceType, resourceId);
                        return Mono.error(SharedErrorCodes.UNAUTHORIZED.wrapAsException("assign " + roleId));
                    }
                    // Ordre des arguments : assign(tenant, ROLE, principalType, principalId, ...).
                    // Le legacy passait (principalType, principalId, roleId) a une signature
                    // (roleId, principalType, principalId) : chaque affectation automatique creee a
                    // la creation d'un projet, d'un bucket, d'une experience... partait en base avec
                    // role_id = "user", principal_type = <id de l'utilisateur> et
                    // principal_id = "project-owner". Donc INTROUVABLE par
                    // findPermissionsForPrincipalAndResource, qui filtre sur principal_type /
                    // principal_id : le createur n'avait aucun droit sur ce qu'il venait de creer.
                    return assign(tenant, roleId, principalType, principalId, resourceType, resourceId);
                });
    }

    @Override
    public Mono<Boolean> hasAnyPermissions(Tenant tenant, List<Scope> scopes) {
        return Flux.fromIterable(scopes)
                .flatMap(s -> hasPermission(tenant, s))
                .any(r -> r);
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, String resourceType, String resourceId, String permission) {
        return hasPermission(tenant, Scope.of(resourceType, resourceId, permission));
    }

    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, Object target, String permission) {
        Tuple2<String, String> t2 = extractTypeAndId(target);
        return hasPermission(tenant, Scope.of(t2.getT1(), t2.getT2(), permission));
    }

    /**
     * Decide si le sujet authentifie a le droit {@code scope.permission} sur
     * {@code scope.type}/{@code scope.id}.
     *
     * <h2>Ce qui a change (correctif S3, {@code docs/plan-relance.md} §2 « correctifs obligatoires »)</h2>
     * <p>Le legacy accordait <strong>tout</strong> a n'importe quel jeton de type {@code CLIENT}
     * — un commentaire {@code // TODO check the permissions of the identity!!!!} suivi d'un
     * {@code return Mono.just(true)}. Concretement : tout client confidentiel d'un realm
     * <em>tenant</em> (un agent MCP, le client {@code proxy} des espaces de travail, n'importe
     * quel client cree a la main dans Keycloak) etait administrateur de son locataire. C'est le
     * prealable n° 1 de l'acte MCP : sans lui, « agents gouvernes » est faux.</p>
     *
     * <p>Desormais, trois chemins et trois seulement :</p>
     * <ol>
     *   <li><strong>Administrateur plateforme</strong> ({@code isAdmin}) : accorde. Le drapeau
     *       n'est pose que par {@code TenantBasedReactiveAuthenticationManagerResolver} apres
     *       avoir resolu le sujet dans les utilisateurs du locataire {@code graal-admin}.</li>
     *   <li><strong>Jeton machine du realm plateforme</strong> ({@code iss} = .../realms/admin) :
     *       accorde, <em>si</em> le jeton porte le role realm exige ({@code platform-admin} par
     *       defaut). Ce sont les appels internes ({@code graal-internal}, {@code graal-seed}).</li>
     *   <li><strong>Tout le reste</strong> — y compris un jeton machine d'un realm tenant — passe
     *       par les affectations en base, exactement comme un utilisateur. Pas d'affectation,
     *       pas de droit.</li>
     * </ol>
     *
     * <p>Note sur les « Applications graal » (R2.1, revue du 2026-09-28) : elles n'heritent PLUS
     * des droits de leur createur. Le resolveur ignore la revendication {@code user} que portaient
     * leurs clients Keycloak ; une Application est un jeton {@code CLIENT}, verifie sous
     * {@code ("client", azp)} — ses propres affectations, rien d'autre (cas 3).</p>
     *
     * <p>Un utilisateur obtient aussi ce que portent les groupes dont il est membre
     * ({@link #groupsOf}).</p>
     */
    @Override
    public Mono<Boolean> hasPermission(Tenant tenant, Scope scope) {
        return
                ReactiveSecurityContextHolder.getContext()
                        .map(cs -> cs.getAuthentication())
                        .flatMap(a -> {
                            InternalAuthentication authentication = (InternalAuthentication) a;

                            if (authentication.isAdmin()) {
                                return Mono.just(true);
                            }

                            if (AuthenticationType.CLIENT.equals(authentication.getType())
                                    && isInternalPlatformToken(authentication)) {
                                return Mono.just(true);
                            }

                            String principalType = principalType(authentication);
                            String principalId = principalId(authentication);

                            if (principalId == null) {
                                log.warn("Denied '{}' on {}/{}: no identifiable principal on a {} token of tenant {}",
                                        scope.getPermission(), scope.getType(), scope.getId(), principalType, tenant.getId());
                                return Mono.just(false);
                            }

                            return this.hasPermission(tenant, scope, principalType, principalId)
                                    .flatMap(direct -> direct || !PRINCIPAL_TYPE_USER.equals(principalType)
                                            ? Mono.just(direct)
                                            // R2.1 : une affectation au GROUPE vaut pour ses membres.
                                            : groupsOf(tenant, principalId)
                                                    .concatMap(groupId -> this.hasPermission(tenant, scope, PRINCIPAL_TYPE_GROUP, groupId))
                                                    .any(granted -> granted))
                                    .doOnNext(b -> {
                                if (log.isTraceEnabled()) {
                                    if (b) {
                                        log.trace("Principal {}/{} is granted '{}' on {}/{}", principalType, principalId, scope.getPermission(), scope.getType(), scope.getId());
                                    } else {
                                        log.trace("Principal {}/{} is denied '{}' on {}/{}", principalType, principalId, scope.getPermission(), scope.getType(), scope.getId());
                                    }
                                }
                            });
                        });
    }

    @Override
    public Mono<Boolean> isPlatformAdministrator() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication authentication
                        && (authentication.isAdmin()
                        || (AuthenticationType.CLIENT.equals(authentication.getType()) && isInternalPlatformToken(authentication))))
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> isHumanPlatformAdministrator() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> a instanceof InternalAuthentication authentication && isHumanPlatformAdministrator(authentication))
                .defaultIfEmpty(false);
    }

    /** Le jeton construit par {@code InternalCall} (ponts en mémoire) : jamais un humain. */
    static final String INTERNAL_CALL_TOKEN = "graal-internal-call";

    /**
     * Un UTILISATEUR du locataire plateforme ({@code isAdmin}, type {@code USER}, utilisateur résolu), jamais un jeton
     * machine : l'identité système du watcher porte {@code isAdmin} mais est un {@code CLIENT}, l'appel interne des
     * ponts et {@code graal-seed} sont des {@code CLIENT} ; le jeton {@code graal-internal-call} est exclu en plus,
     * quel que soit son type.
     */
    static boolean isHumanPlatformAdministrator(InternalAuthentication authentication) {
        if (!authentication.isAdmin() || !AuthenticationType.USER.equals(authentication.getType()) || authentication.getUser() == null) {
            return false;
        }
        return !(authentication.getPrincipal() instanceof Jwt jwt && INTERNAL_CALL_TOKEN.equals(jwt.getTokenValue()));
    }

    /**
     * Type de principal tel qu'il est stocke dans {@code s_iam.role_assignment.principal_type} :
     * {@code user}, {@code client} ou {@code device}, en minuscules.
     */
    protected static String principalType(InternalAuthentication authentication) {
        return authentication.getType().toString().toLowerCase(Locale.ROOT);
    }

    /**
     * Identifiant du principal tel qu'il est stocke dans
     * {@code s_iam.role_assignment.principal_id} :
     * <ul>
     *   <li>un utilisateur (y compris une Application qui porte la revendication {@code user}) :
     *       l'identifiant <strong>interne</strong> de l'utilisateur — celui que rend
     *       {@code GET /me} ;</li>
     *   <li>un jeton machine sans utilisateur : le {@code azp} du jeton, a defaut son {@code sub}.
     *       Pour une Application graal, {@code azp} <em>est</em> son identifiant.</li>
     * </ul>
     * {@code null} si rien n'est identifiable : l'appelant doit alors refuser.
     */
    /** {@link #principalId}, pour les domaines : l'identite sous laquelle le RBAC verifie l'appelant. */
    public static String principalIdOf(InternalAuthentication authentication) {
        return principalId(authentication);
    }

    protected static String principalId(InternalAuthentication authentication) {
        if (authentication.getUser() != null && isNotBlank(authentication.getUser().getId())) {
            return authentication.getUser().getId();
        }
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            String azp = jwt.getClaimAsString("azp");
            return isNotBlank(azp) ? azp.trim() : (isNotBlank(jwt.getSubject()) ? jwt.getSubject().trim() : null);
        }
        return null;
    }

    /**
     * Vrai si le jeton est un jeton machine emis par le realm <strong>plateforme</strong> et
     * portant le role realm exige. C'est le seul cas ou un jeton client garde un blanc-seing :
     * les appels internes de {@code graal-api} vers lui-meme.
     */
    private boolean isInternalPlatformToken(InternalAuthentication authentication) {
        if (!(authentication.getPrincipal() instanceof Jwt jwt)) {
            return false;
        }
        String issuer = jwt.getClaimAsString(JwtClaimNames.ISS);
        if (issuer == null || !issuer.endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
            return false;
        }
        if (!isNotBlank(this.adminRealmRole)) {
            return true;
        }
        if (hasRealmRole(jwt, this.adminRealmRole)) {
            return true;
        }
        log.warn("Machine token {} from the platform realm does not carry the realm role '{}': treated as a regular principal",
                jwt.getClaimAsString("azp"), this.adminRealmRole);
        return false;
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static boolean hasRealmRole(Jwt jwt, String role) {
        Object realmAccess = jwt.getClaim("realm_access");
        if (realmAccess instanceof java.util.Map<?, ?> map) {
            Object roles = map.get("roles");
            if (roles instanceof Iterable<?> iterable) {
                for (Object r : iterable) {
                    if (role.equals(String.valueOf(r))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private Tuple2<String, String> extractTypeAndId(Object target) {
        Class<?> typeClass = ClassUtils.getUserClass(target.getClass());
        String resourceType = typeClass.getSimpleName().toLowerCase(Locale.ROOT);
        String resourceId = invokeGetIdMethod(target, typeClass);

        Assert.notNull(resourceId, "getId() is required to return a non-null value");
        Assert.isInstanceOf(String.class, resourceId, "Getter must provide a return value of type String");
        return Tuples.of(resourceType, resourceId);
    }

    private String invokeGetIdMethod(Object object, Class<?> typeClass) {
        try {
            Method method = typeClass.getMethod("getId");
            return (String) method.invoke(object);
        } catch (Exception ex) {
            throw new RuntimeException("Could not extract identity from object " + object, ex);
        }
    }

    protected static boolean checkPermissions(String permission, List<String> permissions) {
        return Objects.requireNonNull(permissions)
                .stream()
                .map(p -> {
                    if (p.endsWith("*")) {
                        return permission.startsWith(p.substring(0, p.length() - 2));
                    }
                    return permission.equals(p);
                })
                .anyMatch(b -> b);
    }
}
