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
 * The SCIM provisioning of a tenant (ADR 0121).
 *
 * <p><strong>Administration</strong>: under {@code /tenant/admin}, like the external vault or the MFA policy.
 * The token
 * (256 random bits, prefix {@value ScimToken#PREFIX}) is only returned at creation; only its SHA-256 digest
 * is kept.</p>
 *
 * <p><strong>Server</strong>: outside RBAC — the caller is not a user of the tenant but ITS directory,
 * authenticated by the token ({@link #authenticate}). Writes therefore go through the storage and
 * Keycloak ports, not through {@code UserManager}/{@code GroupManager} (which require a user permission), and
 * apply
 * the rules of the ADR:</p>
 * <ul>
 *   <li>a user is a real account of the realm, WITHOUT a password, address verified, linked by
 *       {@code (alias of the linking provider, externalId)}: their first login opens THAT account;</li>
 *   <li>a {@code POST /Users} that designates an existing account (same name or same address, in the database
 *   then in
 *       the realm) ADOPTS it, unless it is already linked to ANOTHER identity of the linking provider
 *       (409 {@code uniqueness});</li>
 *   <li>{@code active: false} disables the account and locks the record; deletion removes the account, the
 *   record,
 *       its memberships and its assignments;</li>
 *   <li>a SCIM group carries {@code metadata.origin = scim}; a name taken by an internal group: 409, never
 *       any adoption; only SCIM groups are visible to the SCIM server.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ScimManager implements ScimManagerInputPort {

    /** A plausible tenant id: nothing else goes to the database. */
    private static final Pattern TENANT_ID = Pattern.compile("^[\\w-]{1,255}$");
    /** The digest compared when none exists: the refusal costs the same computation as a verification. */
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

    /** The linking provider: a broker of the tenant (OIDC, SAML, social), never an LDAP federation. */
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
                    log.info("SCIM token of tenant {} {} (ends with {})", tenant.getId(),
                            current.armed() ? "rotated" : "created", next.tokenLast4());
                    return this.configurations.saveConfiguration(next).map(saved -> new ScimToken(token, saved));
                })));
    }

    @Override
    public Mono<Boolean> deleteConfiguration(Tenant tenant) {
        return asAdministrator(tenant, Mono.defer(() -> this.configurations.deleteConfiguration(tenant.getId())
                .doOnNext(deleted -> log.info("SCIM disarmed for tenant {} ({})", tenant.getId(), deleted ? "configuration removed" : "nothing to remove"))));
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
            throw new IllegalStateException("SHA-256 missing from the JVM", e);
        }
    }

    // --- authentication --------------------------------------------------------------------------------------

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
                    // Always the same comparison (MessageDigest.isEqual is constant-time for equal
                    // lengths, and both are 32 bytes); the result is only decided afterwards.
                    boolean equal = MessageDigest.isEqual(expected, presentedHash);
                    if (!(equal & found.armed() & presented.startsWith(ScimToken.PREFIX))) {
                        return Mono.error(ScimException.unauthorized());
                    }
                    return this.tenants.findTenantById(found.tenantId())
                            .switchIfEmpty(Mono.error(ScimException::unauthorized))
                            .flatMap(tenant -> this.configurations.touch(tenant.getId(), this.instantFactory.now())
                                    // The last use is a piece of information, never a failure of the request.
                                    .onErrorResume(e -> {
                                        log.warn("Last SCIM use of tenant {} not recorded: {}", tenant.getId(), e.toString());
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

    // --- users ------------------------------------------------------------------------------------------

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
                            // A locked account (the administrator of a subscription) is not deleted through the graal
                            // API: the directory must not be able to adopt it and then delete it.
                            return Mono.error(ScimException.uniqueness("The matching account of the tenant is locked: it can not be adopted"));
                        }
                        log.info("SCIM: account {} of tenant {} is adopted", existing.getId(), tenant.getId());
                        return adopt(tenant, existing, input, alias.orElse(null));
                    }
                    return this.remoteUsers.findUserByUsernameOrEmail(tenant, username, email)
                            .flatMap(account -> {
                                log.info("SCIM: account {} of the realm of tenant {} is imported and adopted", account.getRemoteUserId(), tenant.getId());
                                return importAccount(tenant, account, input, alias.orElse(null));
                            })
                            .switchIfEmpty(Mono.defer(() -> provision(tenant, input, username, email, alias.orElse(null))));
                }))
                .map(ScimManager::toScim)
                .onErrorMap(ConflictException.class, ScimManager::uniqueness);
    }

    /** The tenant's linking provider, if there is one. */
    private Mono<Optional<String>> bindingAlias(Tenant tenant) {
        return this.configurations.findConfiguration(tenant.getId())
                .map(c -> Optional.ofNullable(StringUtils.trimToNull(c.identityProviderId())))
                .defaultIfEmpty(Optional.empty());
    }

    /** A tenant account designated by this name or this address (case-insensitive). */
    private static boolean designates(User user, String username, String email) {
        return username.equalsIgnoreCase(user.getUsername())
                || username.equalsIgnoreCase(user.getEmail())
                || username.equalsIgnoreCase(ScimAttributes.text(user.getMetadata(), ScimAttributes.META_USER_NAME))
                || (email != null && (email.equalsIgnoreCase(user.getEmail()) || email.equalsIgnoreCase(user.getUsername())));
    }

    /** A new account: Keycloak (no password, linked), then the graal record; compensated if what follows fails. */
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
        log.info("SCIM: account {} provisioned for tenant {}", user.getId(), tenant.getId());
        return this.remoteUsers.createProvisionedUser(tenant, user, active)
                .flatMap(created -> ensureLink(tenant, created.getRemoteUserId(), alias, input.externalId(), input.userName())
                        .then(Mono.defer(() -> this.users.createUser(tenant, created)))
                        .onErrorResume(error -> this.remoteUsers.deleteUser(tenant, created)
                                .onErrorResume(cleanup -> {
                                    log.error("SCIM: realm account {} remains orphaned", created.getRemoteUserId(), cleanup);
                                    return Mono.empty();
                                })
                                .then(Mono.error(error))));
    }

    /** A realm account without a graal record: the record is created, then the account adopted. */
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
     * Sets the SCIM state on an existing record: marks, profile, active state. Keycloak first (link already set by
     * the caller), the record next. {@code transitions} false (adoption): an {@code active: true} does not unlock
     * a record locked for another reason (the administrator of a subscription).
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

    /** The SCIM marks of the record ({@link ScimAttributes}). */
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
     * The {@code (alias, externalId)} link of the account: set if missing; if already there, it must designate the
     * same
     * identity (otherwise 409 {@code uniqueness}: the account belongs to another person of the directory). Without a
     * linking
     * provider, without {@code externalId} or without a realm account: nothing.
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
                    log.info("SCIM: account {} linked to provider {} of tenant {}", remoteUserId, alias, tenant.getId());
                    return this.remoteUsers.linkFederatedIdentity(tenant, remoteUserId, new FederatedIdentityLink(alias, externalId, userName));
                });
    }

    @Override
    public Mono<Boolean> deleteUser(Tenant tenant, String id) {
        return this.users.findUserById(tenant, id)
                .flatMap(user -> {
                    log.info("SCIM: deletion of account {} of tenant {}", id, tenant.getId());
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

    /** The SCIM state; a record never touched by SCIM is active. */
    private static boolean activeOf(User user) {
        Object value = user.getMetadata() == null ? null : user.getMetadata().any().get(ScimAttributes.META_ACTIVE);
        return value == null || !"false".equalsIgnoreCase(value.toString());
    }

    private static Throwable uniqueness(ConflictException conflict) {
        return ScimException.uniqueness(conflict.getError() == null ? "Conflict" : conflict.getError().getMessage());
    }

    // --- groups -----------------------------------------------------------------------------------------------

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
                    log.info("SCIM: group {} created for tenant {}", group.getId(), tenant.getId());
                    return this.groups.createGroup(tenant, group)
                            .flatMap(created -> Flux.fromIterable(members)
                                    .concatMap(userId -> this.groups.addMember(tenant, created.getId(), userId))
                                    .then(toScim(tenant, created, true)));
                })));
    }

    /** 400 {@code invalidValue} if an id designates no user of the tenant (never a 500). */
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
        // The repository removes with the group its memberships AND the assignments of which it is the principal.
        return scimGroup(tenant, id)
                .flatMap(group -> {
                    log.info("SCIM: deletion of group {} of tenant {}", id, tenant.getId());
                    return this.groups.deleteGroupById(tenant, id).thenReturn(true);
                });
    }
}
