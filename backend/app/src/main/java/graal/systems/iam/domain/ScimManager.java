package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.Group;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.FederatedIdentityLink;
import graal.systems.iam.IdentityProviderTypes;
import graal.systems.iam.ScimAttributes;
import graal.systems.iam.ScimConfiguration;
import graal.systems.iam.ScimException;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimToken;
import graal.systems.iam.ScimUser;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.iam.adapter.ScimConfigurationRepositoryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.iam.port.ScimManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Le provisionnement SCIM d'un locataire (ADR 0121).
 *
 * <p><strong>Administration</strong> : sous {@code /tenant/admin}, comme le coffre externe ou la politique MFA. Le jeton
 * (256 bits aléatoires, préfixe {@value ScimToken#PREFIX}) n'est rendu qu'à sa création ; seule son empreinte SHA-256
 * est gardée.</p>
 *
 * <p><strong>Serveur</strong> : hors RBAC — l'appelant n'est pas un utilisateur du locataire mais SON annuaire,
 * authentifié par le jeton ({@link #authenticate}). Les écritures passent donc par les ports de stockage et de
 * Keycloak, pas par {@code UserManager}/{@code GroupManager} (qui exigent un droit d'utilisateur), et appliquent
 * les règles de l'ADR :</p>
 * <ul>
 *   <li>un utilisateur est un vrai compte du realm, SANS mot de passe, adresse vérifiée, lié par
 *       {@code (alias du fournisseur de liaison, externalId)} : sa première connexion ouvre CE compte ;</li>
 *   <li>un {@code POST /Users} qui désigne un compte existant (même nom ou même adresse, en base puis dans le realm)
 *       l'ADOPTE, sauf s'il est déjà lié à une AUTRE identité du fournisseur de liaison (409 {@code uniqueness}) ;</li>
 *   <li>{@code active: false} désactive le compte et verrouille la fiche ; la suppression retire le compte, la fiche,
 *       ses appartenances et ses affectations ;</li>
 *   <li>un groupe SCIM porte {@code metadata.origin = scim} ; un nom pris par un groupe interne : 409, jamais
 *       d'adoption ; seuls les groupes SCIM sont visibles du serveur SCIM.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ScimManager implements ScimManagerInputPort {

    /** Un identifiant de locataire plausible : rien d'autre ne part en base. */
    private static final Pattern TENANT_ID = Pattern.compile("^[\\w-]{1,255}$");
    /** L'empreinte comparée quand aucune n'existe : le refus coûte le même calcul qu'une vérification. */
    private static final byte[] NO_HASH = new byte[32];
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String BEARER = "Bearer ";

    private final ScimConfigurationRepositoryAdapter configurations;
    private final LocalUserRepositoryAdapter users;
    private final LocalGroupRepositoryAdapter groups;
    private final RemoteUserRegistryAdapter remoteUsers;
    private final LocalIdentityProviderRepositoryAdapter identityProviders;
    private final TenantRegistryAdapter tenants;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;

    // --- administration ----------------------------------------------------------------------------------------

    @Override
    public Mono<ScimConfiguration> findConfiguration(Tenant tenant) {
        return asAdministrator(tenant, Mono.defer(() -> this.configurations.findConfiguration(tenant.getId())
                .defaultIfEmpty(ScimConfiguration.none(tenant.getId()))));
    }

    @Override
    public Mono<ScimConfiguration> updateConfiguration(Tenant tenant, String identityProviderId) {
        String provider = StringUtils.trimToNull(identityProviderId);
        return asAdministrator(tenant, Mono.defer(() -> bindingProvider(tenant, provider)
                .then(this.configurations.findConfiguration(tenant.getId()).defaultIfEmpty(ScimConfiguration.none(tenant.getId())))
                .flatMap(current -> {
                    Instant now = this.instantFactory.now();
                    return this.configurations.saveConfiguration(new ScimConfiguration(tenant.getId(), current.tokenHash(),
                            current.tokenLast4(), provider, current.created() == null ? now : current.created(), now,
                            current.tokenRotated(), current.lastUsed()));
                })));
    }

    /** Le fournisseur de liaison : un courtier du locataire (OIDC, SAML, social), jamais une fédération LDAP. */
    private Mono<Void> bindingProvider(Tenant tenant, String provider) {
        if (provider == null) {
            return Mono.empty();
        }
        return this.identityProviders.findIdentityProviderById(tenant, provider)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.SCIM_IDENTITY_PROVIDER_INVALID.wrapAsException(provider,
                        "no such identity provider in the tenant")))
                .flatMap(found -> IdentityProviderTypes.isFederation(found.getType())
                        ? Mono.error(StandardErrorCodes.SCIM_IDENTITY_PROVIDER_INVALID.wrapAsException(provider,
                        "a directory federation (" + found.getType() + ") has no brokered identity to link"))
                        : Mono.empty())
                .then();
    }

    @Override
    public Mono<ScimToken> rotateToken(Tenant tenant) {
        return asAdministrator(tenant, Mono.defer(() -> this.configurations.findConfiguration(tenant.getId())
                .defaultIfEmpty(ScimConfiguration.none(tenant.getId()))
                .flatMap(current -> {
                    Instant now = this.instantFactory.now();
                    String token = newToken();
                    ScimConfiguration next = new ScimConfiguration(tenant.getId(), HexFormat.of().formatHex(sha256(token)),
                            token.substring(token.length() - 4), current.identityProviderId(),
                            current.created() == null ? now : current.created(), now, now, null);
                    log.info("Jeton SCIM du locataire {} {} (se termine par {})", tenant.getId(),
                            current.armed() ? "tourné" : "créé", next.tokenLast4());
                    return this.configurations.saveConfiguration(next).map(saved -> new ScimToken(token, saved));
                })));
    }

    @Override
    public Mono<Boolean> deleteConfiguration(Tenant tenant) {
        return asAdministrator(tenant, Mono.defer(() -> this.configurations.deleteConfiguration(tenant.getId())
                .doOnNext(deleted -> log.info("SCIM désarmé pour le locataire {} ({})", tenant.getId(), deleted ? "configuration retirée" : "rien à retirer"))));
    }

    private <T> Mono<T> asAdministrator(Tenant tenant, Mono<T> action) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN, action);
    }

    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return ScimToken.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 absent de la JVM", e);
        }
    }

    // --- authentification --------------------------------------------------------------------------------------

    @Override
    public Mono<Tenant> authenticate(String tenantId, String authorization) {
        String presented = authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
                ? authorization.substring(BEARER.length()).trim() : "";
        byte[] presentedHash = sha256(presented);
        Mono<ScimConfiguration> configuration = tenantId != null && TENANT_ID.matcher(tenantId).matches()
                ? this.configurations.findConfiguration(tenantId) : Mono.empty();
        return configuration
                .defaultIfEmpty(ScimConfiguration.none(null))
                .flatMap(found -> {
                    byte[] expected = found.armed() ? decode(found.tokenHash()) : NO_HASH;
                    // Toujours la même comparaison (MessageDigest.isEqual est en temps constant pour des longueurs
                    // égales, et les deux font 32 octets) ; le résultat ne se décide qu'après.
                    boolean equal = MessageDigest.isEqual(expected, presentedHash);
                    if (!(equal & found.armed() & presented.startsWith(ScimToken.PREFIX))) {
                        return Mono.error(ScimException.unauthorized());
                    }
                    return this.tenants.findTenantById(found.tenantId())
                            .switchIfEmpty(Mono.error(ScimException::unauthorized))
                            .flatMap(tenant -> this.configurations.touch(tenant.getId(), this.instantFactory.now())
                                    // Le dernier usage est une information, jamais une panne de la requête.
                                    .onErrorResume(e -> {
                                        log.warn("Dernier usage SCIM du locataire {} non noté : {}", tenant.getId(), e.toString());
                                        return Mono.empty();
                                    })
                                    .thenReturn(tenant));
                });
    }

    private static byte[] decode(String hex) {
        try {
            byte[] bytes = HexFormat.of().parseHex(hex);
            return bytes.length == 32 ? bytes : NO_HASH;
        } catch (IllegalArgumentException e) {
            return NO_HASH;
        }
    }

    // --- utilisateurs ------------------------------------------------------------------------------------------

    @Override
    public Flux<ScimUser> findUsers(Tenant tenant) {
        return this.users.findUsers(tenant).map(ScimManager::toScim);
    }

    @Override
    public Mono<ScimUser> findUser(Tenant tenant, String id) {
        return this.users.findUserById(tenant, id).map(ScimManager::toScim);
    }

    @Override
    public Mono<ScimUser> createUser(Tenant tenant, ScimUser input) {
        if (StringUtils.isBlank(input.userName())) {
            return Mono.error(ScimException.invalidValue("userName is required"));
        }
        String username = input.userName().trim().toLowerCase(Locale.ROOT);
        String email = StringUtils.trimToNull(input.email());
        return bindingAlias(tenant)
                .flatMap(alias -> this.users.findUsers(tenant).collectList().flatMap(all -> {
                    if (StringUtils.isNotBlank(input.externalId()) && all.stream().anyMatch(u -> ScimAttributes.isScimUser(u)
                            && input.externalId().equalsIgnoreCase(externalId(u)))) {
                        return Mono.error(ScimException.uniqueness("A user with this externalId is already provisioned"));
                    }
                    List<User> matches = all.stream().filter(u -> designates(u, username, email)).toList();
                    if (matches.size() > 1) {
                        return Mono.error(ScimException.uniqueness("Several accounts of the tenant match this userName or email"));
                    }
                    if (matches.size() == 1) {
                        User existing = matches.getFirst();
                        if (ScimAttributes.isScimUser(existing)) {
                            return Mono.error(ScimException.uniqueness("A user with this userName is already provisioned"));
                        }
                        if (existing.isLocked()) {
                            // Un compte verrouillé (l'administrateur d'une souscription) ne se supprime pas par l'API
                            // graal : l'annuaire ne doit pas pouvoir l'adopter puis le supprimer.
                            return Mono.error(ScimException.uniqueness("The matching account of the tenant is locked: it can not be adopted"));
                        }
                        log.info("SCIM : le compte {} du locataire {} est adopté", existing.getId(), tenant.getId());
                        return adopt(tenant, existing, input, alias.orElse(null));
                    }
                    return this.remoteUsers.findUserByUsernameOrEmail(tenant, username, email)
                            .flatMap(account -> {
                                log.info("SCIM : le compte {} du realm du locataire {} est importé et adopté", account.getRemoteUserId(), tenant.getId());
                                return importAccount(tenant, account, input, alias.orElse(null));
                            })
                            .switchIfEmpty(Mono.defer(() -> provision(tenant, input, username, email, alias.orElse(null))));
                }))
                .map(ScimManager::toScim)
                .onErrorMap(ConflictException.class, ScimManager::uniqueness);
    }

    /** Le fournisseur de liaison du locataire, s'il en a un. */
    private Mono<Optional<String>> bindingAlias(Tenant tenant) {
        return this.configurations.findConfiguration(tenant.getId())
                .map(c -> Optional.ofNullable(StringUtils.trimToNull(c.identityProviderId())))
                .defaultIfEmpty(Optional.empty());
    }

    /** Un compte du locataire désigné par ce nom ou cette adresse (sans casse). */
    private static boolean designates(User user, String username, String email) {
        return username.equalsIgnoreCase(user.getUsername())
                || username.equalsIgnoreCase(user.getEmail())
                || username.equalsIgnoreCase(ScimAttributes.text(user.getMetadata(), ScimAttributes.META_USER_NAME))
                || (email != null && (email.equalsIgnoreCase(user.getEmail()) || email.equalsIgnoreCase(user.getUsername())));
    }

    /** Un compte neuf : Keycloak (sans mot de passe, lié), puis la fiche graal ; compensé si la suite échoue. */
    private Mono<User> provision(Tenant tenant, ScimUser input, String username, String email, String alias) {
        Instant now = this.instantFactory.now();
        boolean active = !Boolean.FALSE.equals(input.active());
        User user = new User();
        user.setId(UUID.randomUUID().toString());
        user.setUsername(username);
        user.setEmail(email);
        user.setFirstname(input.givenName());
        user.setLastname(input.familyName());
        user.setOrigin(ScimAttributes.ORIGIN);
        user.setMetadata(new Metadata());
        user.setCreated(now);
        user.setUpdated(now);
        user.setLocked(!active);
        mark(user, input, active);
        log.info("SCIM : compte {} provisionné pour le locataire {}", user.getId(), tenant.getId());
        return this.remoteUsers.createProvisionedUser(tenant, user, active)
                .flatMap(created -> ensureLink(tenant, created.getRemoteUserId(), alias, input.externalId(), input.userName())
                        .then(Mono.defer(() -> this.users.createUser(tenant, created)))
                        .onErrorResume(error -> this.remoteUsers.deleteUser(tenant, created)
                                .onErrorResume(cleanup -> {
                                    log.error("SCIM : le compte {} du realm reste orphelin", created.getRemoteUserId(), cleanup);
                                    return Mono.empty();
                                })
                                .then(Mono.error(error))));
    }

    /** Un compte du realm sans fiche graal : la fiche est créée, puis le compte adopté. */
    private Mono<User> importAccount(Tenant tenant, User account, ScimUser input, String alias) {
        Instant now = this.instantFactory.now();
        account.setId(UUID.randomUUID().toString());
        account.setCreated(now);
        account.setUpdated(now);
        return ensureLink(tenant, account.getRemoteUserId(), alias, input.externalId(), input.userName())
                .then(Mono.defer(() -> this.users.createUser(tenant, account)))
                .flatMap(created -> apply(tenant, created, input, alias, false));
    }

    private Mono<User> adopt(Tenant tenant, User existing, ScimUser input, String alias) {
        return ensureLink(tenant, existing.getRemoteUserId(), alias, input.externalId(), input.userName())
                .then(Mono.defer(() -> apply(tenant, existing, input, alias, false)));
    }

    @Override
    public Mono<ScimUser> replaceUser(Tenant tenant, String id, ScimUser input) {
        return this.users.findUserById(tenant, id)
                .flatMap(existing -> bindingAlias(tenant).flatMap(alias -> this.users.findUsers(tenant).collectList().flatMap(all -> {
                    if (StringUtils.isNotBlank(input.externalId()) && all.stream().anyMatch(u -> !u.getId().equals(id) && ScimAttributes.isScimUser(u)
                            && input.externalId().equalsIgnoreCase(externalId(u)))) {
                        return Mono.error(ScimException.uniqueness("Another user is provisioned with this externalId"));
                    }
                    if (StringUtils.isNotBlank(input.userName())) {
                        String username = input.userName().trim().toLowerCase(Locale.ROOT);
                        if (all.stream().anyMatch(u -> !u.getId().equals(id) && designates(u, username, null))) {
                            return Mono.error(ScimException.uniqueness("Another user of the tenant has this userName"));
                        }
                    }
                    return ensureLink(tenant, existing.getRemoteUserId(), alias.orElse(null), input.externalId(),
                            StringUtils.defaultIfBlank(input.userName(), existing.getUsername()))
                            .then(Mono.defer(() -> apply(tenant, existing, input, alias.orElse(null), true)));
                })))
                .map(ScimManager::toScim)
                .onErrorMap(ConflictException.class, ScimManager::uniqueness);
    }

    /**
     * Pose l'état SCIM sur une fiche existante : marques, profil, état actif. Keycloak d'abord (lien déjà posé par
     * l'appelant), la fiche ensuite. {@code transitions} faux (adoption) : un {@code active: true} ne déverrouille
     * pas une fiche verrouillée pour une autre raison (l'administrateur d'une souscription).
     */
    private Mono<User> apply(Tenant tenant, User user, ScimUser input, String alias, boolean transitions) {
        boolean wasActive = activeOf(user);
        boolean active = input.active() == null ? wasActive : input.active();
        boolean profile = changes(user.getFirstname(), input.givenName()) || changes(user.getLastname(), input.familyName())
                || changes(user.getEmail(), input.email());
        if (input.givenName() != null) {
            user.setFirstname(input.givenName());
        }
        if (input.familyName() != null) {
            user.setLastname(input.familyName());
        }
        if (StringUtils.isNotBlank(input.email())) {
            user.setEmail(input.email().trim());
        }
        user.setOrigin(ScimAttributes.ORIGIN);
        if (user.getMetadata() == null) {
            user.setMetadata(new Metadata());
        }
        mark(user, input, active);
        user.setUpdated(this.instantFactory.now());
        boolean enable = active != wasActive || (!active && !user.isLocked());
        if (!active) {
            user.setLocked(true);
        } else if (transitions && !wasActive) {
            user.setLocked(false);
        }
        Mono<Void> remote = Mono.empty();
        if (StringUtils.isNotBlank(user.getRemoteUserId())) {
            if (profile) {
                remote = remote.then(this.remoteUsers.updateUser(tenant, user).then());
            }
            if (enable) {
                remote = remote.then(this.remoteUsers.setEnabled(tenant, user.getRemoteUserId(), active));
            }
        }
        return remote.then(Mono.defer(() -> this.users.updateUser(tenant, user)));
    }

    private static boolean changes(String current, String next) {
        return next != null && !Objects.equals(StringUtils.trimToNull(current), StringUtils.trimToNull(next));
    }

    /** Les marques SCIM de la fiche ({@link ScimAttributes}). */
    private static void mark(User user, ScimUser input, boolean active) {
        Metadata metadata = user.getMetadata();
        if (input.externalId() != null) {
            metadata.set(ScimAttributes.META_EXTERNAL_ID, input.externalId());
        }
        if (StringUtils.isNotBlank(input.userName())) {
            metadata.set(ScimAttributes.META_USER_NAME, input.userName().trim());
        }
        if (input.displayName() != null) {
            metadata.set(ScimAttributes.META_DISPLAY_NAME, input.displayName());
        }
        metadata.set(ScimAttributes.META_ACTIVE, active);
    }

    /**
     * Le lien {@code (alias, externalId)} du compte : posé s'il manque ; déjà là, il doit désigner la même identité
     * (sinon 409 {@code uniqueness} : le compte appartient à une autre personne de l'annuaire). Sans fournisseur de
     * liaison, sans {@code externalId} ou sans compte du realm : rien.
     */
    private Mono<Void> ensureLink(Tenant tenant, String remoteUserId, String alias, String externalId, String userName) {
        if (alias == null || StringUtils.isBlank(externalId) || StringUtils.isBlank(remoteUserId)) {
            return Mono.empty();
        }
        return this.remoteUsers.findFederatedIdentities(tenant, remoteUserId)
                .filter(link -> alias.equals(link.identityProvider()))
                .collectList()
                .flatMap(links -> {
                    if (!links.isEmpty()) {
                        return links.stream().anyMatch(link -> externalId.equalsIgnoreCase(link.userId()))
                                ? Mono.<Void>empty()
                                : Mono.<Void>error(ScimException.uniqueness("The account is already linked to another identity of " + alias));
                    }
                    log.info("SCIM : compte {} lié au fournisseur {} du locataire {}", remoteUserId, alias, tenant.getId());
                    return this.remoteUsers.linkFederatedIdentity(tenant, remoteUserId, new FederatedIdentityLink(alias, externalId, userName));
                });
    }

    @Override
    public Mono<Boolean> deleteUser(Tenant tenant, String id) {
        return this.users.findUserById(tenant, id)
                .flatMap(user -> {
                    log.info("SCIM : suppression du compte {} du locataire {}", id, tenant.getId());
                    return this.remoteUsers.deleteUser(tenant, user)
                            .then(this.users.deleteUserById(tenant, id))
                            .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "user", id)))
                            .thenReturn(true);
                });
    }

    static ScimUser toScim(User user) {
        Metadata metadata = user.getMetadata();
        String userName = StringUtils.defaultIfBlank(ScimAttributes.text(metadata, ScimAttributes.META_USER_NAME), user.getUsername());
        String displayName = ScimAttributes.text(metadata, ScimAttributes.META_DISPLAY_NAME);
        if (displayName == null) {
            displayName = StringUtils.trimToNull(StringUtils.defaultString(user.getFirstname()) + " " + StringUtils.defaultString(user.getLastname()));
        }
        return new ScimUser(user.getId(), userName, externalId(user), activeOf(user),
                StringUtils.defaultIfBlank(displayName, userName), user.getFirstname(), user.getLastname(), user.getEmail(),
                user.getCreated(), user.getUpdated());
    }

    private static String externalId(User user) {
        return ScimAttributes.text(user.getMetadata(), ScimAttributes.META_EXTERNAL_ID);
    }

    /** L'état SCIM ; une fiche jamais touchée par SCIM est active. */
    private static boolean activeOf(User user) {
        Object value = user.getMetadata() == null ? null : user.getMetadata().any().get(ScimAttributes.META_ACTIVE);
        return value == null || !"false".equalsIgnoreCase(value.toString());
    }

    private static Throwable uniqueness(ConflictException conflict) {
        return ScimException.uniqueness(conflict.getError() == null ? "Conflict" : conflict.getError().getMessage());
    }

    // --- groupes -----------------------------------------------------------------------------------------------

    @Override
    public Flux<ScimGroup> findGroups(Tenant tenant, boolean members) {
        return this.groups.findGroups(tenant)
                .filter(ScimAttributes::isScimGroup)
                .concatMap(group -> toScim(tenant, group, members));
    }

    @Override
    public Mono<ScimGroup> findGroup(Tenant tenant, String id, boolean members) {
        return scimGroup(tenant, id).flatMap(group -> toScim(tenant, group, members));
    }

    private Mono<Group> scimGroup(Tenant tenant, String id) {
        return this.groups.findGroupById(tenant, id).filter(ScimAttributes::isScimGroup);
    }

    private Mono<ScimGroup> toScim(Tenant tenant, Group group, boolean members) {
        Mono<List<ScimGroup.Member>> list = members
                ? this.groups.findMemberIds(tenant, group.getId())
                .concatMap(userId -> this.users.findUserById(tenant, userId)
                        .map(user -> new ScimGroup.Member(user.getId(), StringUtils.defaultIfBlank(
                                ScimAttributes.text(user.getMetadata(), ScimAttributes.META_USER_NAME), user.getUsername()))))
                .collectList()
                : Mono.just(List.of());
        return list.map(found -> new ScimGroup(group.getId(), group.getName(),
                ScimAttributes.text(group.getMetadata(), ScimAttributes.META_EXTERNAL_ID), members ? found : null,
                group.getCreated(), group.getUpdated()));
    }

    @Override
    public Mono<ScimGroup> createGroup(Tenant tenant, ScimGroup input) {
        if (StringUtils.isBlank(input.displayName())) {
            return Mono.error(ScimException.invalidValue("displayName is required"));
        }
        String name = input.displayName().trim();
        Set<String> members = new LinkedHashSet<>();
        if (input.members() != null) {
            input.members().forEach(m -> members.add(m.value()));
        }
        return this.groups.findGroups(tenant)
                .filter(group -> name.equalsIgnoreCase(group.getName()))
                .hasElements()
                .flatMap(taken -> taken
                        ? Mono.<ScimGroup>error(ScimException.uniqueness("A group named " + name + " already exists in the tenant"))
                        : knownUsers(tenant, members).then(Mono.defer(() -> {
                    Instant now = this.instantFactory.now();
                    Group group = new Group();
                    group.setId(UUID.randomUUID().toString());
                    group.setTenantId(tenant.getId());
                    group.setName(name);
                    group.setCreated(now);
                    group.setUpdated(now);
                    Metadata metadata = new Metadata();
                    metadata.set(ScimAttributes.META_ORIGIN, ScimAttributes.ORIGIN);
                    if (input.externalId() != null) {
                        metadata.set(ScimAttributes.META_EXTERNAL_ID, input.externalId());
                    }
                    group.setMetadata(metadata);
                    log.info("SCIM : groupe {} créé pour le locataire {}", group.getId(), tenant.getId());
                    return this.groups.createGroup(tenant, group)
                            .flatMap(created -> Flux.fromIterable(members)
                                    .concatMap(userId -> this.groups.addMember(tenant, created.getId(), userId))
                                    .then(toScim(tenant, created, true)));
                })));
    }

    /** 400 {@code invalidValue} si un identifiant ne désigne aucun utilisateur du locataire (jamais un 500). */
    private Mono<Void> knownUsers(Tenant tenant, Set<String> ids) {
        return Flux.fromIterable(ids)
                .concatMap(id -> StringUtils.isBlank(id)
                        ? Mono.<User>error(ScimException.invalidValue("A member has no value"))
                        : this.users.findUserById(tenant, id)
                        .switchIfEmpty(Mono.error(() -> ScimException.invalidValue("Member " + id + " is not a user of the tenant"))))
                .then();
    }

    @Override
    public Mono<ScimGroup> updateGroup(Tenant tenant, String id, ScimGroupChange change) {
        return scimGroup(tenant, id)
                .flatMap(group -> {
                    String name = change.displayName() == null ? null : change.displayName().trim();
                    if (name != null && name.isEmpty()) {
                        return Mono.error(ScimException.invalidValue("displayName can not be empty"));
                    }
                    Mono<Boolean> taken = name == null || name.equalsIgnoreCase(group.getName()) ? Mono.just(false)
                            : this.groups.findGroups(tenant).filter(g -> !g.getId().equals(id) && name.equalsIgnoreCase(g.getName())).hasElements();
                    return taken.flatMap(isTaken -> isTaken
                            ? Mono.<ScimGroup>error(ScimException.uniqueness("A group named " + name + " already exists in the tenant"))
                            : this.groups.findMemberIds(tenant, id).collectList().flatMap(current -> {
                        Set<String> target = new LinkedHashSet<>(change.replaceMembers() != null ? change.replaceMembers() : current);
                        if (change.removeMembers() != null) {
                            target.removeAll(change.removeMembers());
                        }
                        if (change.addMembers() != null) {
                            target.addAll(change.addMembers());
                        }
                        Set<String> added = new LinkedHashSet<>(target);
                        added.removeAll(current);
                        List<String> removed = new ArrayList<>(current);
                        removed.removeAll(target);
                        boolean renamed = name != null && !name.equals(group.getName());
                        boolean reidentified = change.externalId() != null
                                && !change.externalId().equals(ScimAttributes.text(group.getMetadata(), ScimAttributes.META_EXTERNAL_ID));
                        return knownUsers(tenant, added)
                                .then(Flux.fromIterable(added).concatMap(userId -> this.groups.addMember(tenant, id, userId)).then())
                                .then(Flux.fromIterable(removed).concatMap(userId -> this.groups.removeMember(tenant, id, userId)).then())
                                .then(Mono.defer(() -> {
                                    if (!renamed && !reidentified) {
                                        return Mono.just(group);
                                    }
                                    if (renamed) {
                                        group.setName(name);
                                    }
                                    if (reidentified) {
                                        group.getMetadata().set(ScimAttributes.META_EXTERNAL_ID, change.externalId());
                                    }
                                    group.setUpdated(this.instantFactory.now());
                                    return this.groups.updateGroup(tenant, group);
                                }))
                                .flatMap(updated -> toScim(tenant, updated, true));
                    }));
                });
    }

    @Override
    public Mono<Boolean> deleteGroup(Tenant tenant, String id) {
        // Le dépôt retire avec le groupe ses appartenances ET les affectations dont il est le principal.
        return scimGroup(tenant, id)
                .flatMap(group -> {
                    log.info("SCIM : suppression du groupe {} du locataire {}", id, tenant.getId());
                    return this.groups.deleteGroupById(tenant, id).thenReturn(true);
                });
    }
}
