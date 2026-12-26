/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.domain;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.AuthenticationType;
import graal.systems.core.ConflictException;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.ForbiddenException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.SharedConstants;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.iam.NewPersonalToken;
import graal.systems.iam.PersonalToken;
import graal.systems.iam.PersonalTokenView;
import graal.systems.iam.ScimAttributes;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.PersonalTokenRepositoryAdapter;
import graal.systems.iam.adapter.RemoteUserRegistryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.iam.port.PersonalTokenInputPort;
import graal.systems.security.audit.AuditTrail;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Personal tokens (ADR 0138).
 *
 * <p>Nothing about a token is kept in memory: its row is read at each use, so a revocation or a deletion holds at once on
 * every replica. The only thing remembered is what the identity server said of an account, for less than a minute; when it
 * cannot be asked, the token is refused.</p>
 *
 * <p>A token carries no right. {@link TokenHolder#authentication()} names the person, and every permission is then decided
 * from their assignments in the database at the moment of the question, never with the rights of a platform
 * administrator.</p>
 */
@Slf4j
@Service
public class PersonalTokenManager implements PersonalTokenInputPort {

    /** The closed list of what a token may be created for. */
    public static final Set<String> SCOPES = Set.of("lake:query");

    /** The issuer of the authentication of a token: not a realm, hence never a platform token. */
    public static final String ISSUER = "http://graal-api.internal/personal-token";

    static final String TOKEN_CLAIM = "graal_personal_token";

    static final int NAME_MAX_LENGTH = 100;
    static final int DEFAULT_DAYS = 30;

    /** Under the minute within which the loss of an account must be noticed, by whoever remembers an answer too. */
    static final Duration ACCOUNT_REMEMBERED = Duration.ofSeconds(50);
    static final Duration ANSWER_HOLDS = Duration.ofSeconds(55);

    /** What the identity server said of an account, and when it was asked. */
    private record Account(boolean active, Instant asked) {
    }

    private static final Duration ACCOUNT_PATIENCE = Duration.ofSeconds(5);
    private static final Duration LAST_USE_PRECISION = Duration.ofMinutes(1);

    private final PersonalTokenRepositoryAdapter tokens;
    private final LocalUserRepositoryAdapter users;
    private final RemoteUserRegistryAdapter accounts;
    private final TenantRegistryAdapter tenants;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;
    private final boolean enabled;
    private final Duration maxLifetime;
    private final int maxPerUser;
    private final Cache<String, Account> knownAccounts;

    @Autowired
    public PersonalTokenManager(PersonalTokenRepositoryAdapter tokens, LocalUserRepositoryAdapter users,
                                RemoteUserRegistryAdapter accounts, TenantRegistryAdapter tenants, RbacService rbacService,
                                InstantFactory instantFactory,
                                @Value("${graal.personal-tokens.enabled:false}") boolean enabled,
                                @Value("${graal.personal-tokens.max-lifetime:P90D}") Duration maxLifetime,
                                @Value("${graal.personal-tokens.max-per-user:10}") int maxPerUser) {
        this(tokens, users, accounts, tenants, rbacService, instantFactory, enabled, maxLifetime, maxPerUser, Ticker.systemTicker());
    }

    PersonalTokenManager(PersonalTokenRepositoryAdapter tokens, LocalUserRepositoryAdapter users,
                         RemoteUserRegistryAdapter accounts, TenantRegistryAdapter tenants, RbacService rbacService,
                         InstantFactory instantFactory, boolean enabled, Duration maxLifetime, int maxPerUser, Ticker ticker) {
        if (maxLifetime.compareTo(Duration.ofDays(1)) < 0) {
            throw new IllegalStateException("graal.personal-tokens.max-lifetime is under one day");
        }
        this.tokens = tokens;
        this.users = users;
        this.accounts = accounts;
        this.tenants = tenants;
        this.rbacService = rbacService;
        this.instantFactory = instantFactory;
        this.enabled = enabled;
        this.maxLifetime = maxLifetime;
        this.maxPerUser = maxPerUser;
        this.knownAccounts = CacheBuilder.newBuilder()
                .expireAfterWrite(ACCOUNT_REMEMBERED)
                .maximumSize(10_000)
                .ticker(ticker)
                .build();
    }

    // --- use --------------------------------------------------------------------------------------------------

    @Override
    public Mono<TokenHolder> authenticate(String presented, String scope) {
        PersonalTokens.Parsed parsed = PersonalTokens.parse(presented).orElse(null);
        if (!this.enabled || parsed == null || scope == null || !SCOPES.contains(scope)) {
            return Mono.empty();
        }
        return this.tenants.findTenantById(parsed.tenantId())
                .flatMap(tenant -> this.tokens.find(tenant, parsed.tokenId())
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        // The digest is compared even without a row: an unknown identifier answers like a wrong secret.
                        .filter(found -> PersonalTokens.matches(parsed.secret(),
                                found.map(PersonalToken::secretHash).orElse(PersonalTokens.NO_DIGEST)) && found.isPresent())
                        .map(java.util.Optional::orElseThrow)
                        .filter(token -> token.usableAt(this.instantFactory.now()) && token.scopes().contains(scope))
                        .flatMap(token -> owner(tenant, token)
                                .flatMap(user -> account(tenant, user.getRemoteUserId())
                                        .filter(Account::active)
                                        .flatMap(account -> used(tenant, token)
                                                .thenReturn(new TokenHolder(tenant, user.getId(), token.id(),
                                                        authenticationOf(tenant, token, user), until(token, account)))))))
                .onErrorResume(e -> {
                    // The type only: nothing that comes from the request is worth the risk of writing it.
                    log.warn("Personal token {} of tenant {} refused, it could not be checked: {}",
                            parsed.tokenId(), parsed.tenantId(), e.getClass().getName());
                    return Mono.empty();
                });
    }

    /** The owner, if they are still the same person and still of this organization. */
    private Mono<User> owner(Tenant tenant, PersonalToken token) {
        return this.users.findUserById(tenant, token.userId())
                .filter(user -> user.getRemoteUserId() != null && user.getRemoteUserId().equals(token.remoteUserId()))
                .filter(PersonalTokenManager::activeInDirectory);
    }

    private static Instant until(PersonalToken token, Account account) {
        Instant asksAgain = account.asked().plus(ANSWER_HOLDS);
        return asksAgain.isBefore(token.expires()) ? asksAgain : token.expires();
    }

    /** What SCIM said, which holds at once; an account never touched by SCIM is active. */
    private static boolean activeInDirectory(User user) {
        Object value = user.getMetadata() == null ? null : user.getMetadata().any().get(ScimAttributes.META_ACTIVE);
        return value == null || !"false".equalsIgnoreCase(value.toString());
    }

    /** Whether they can still sign in; empty when the identity server does not know them. */
    private Mono<Account> account(Tenant tenant, String remoteUserId) {
        String key = tenant.getRealm() + "/" + remoteUserId;
        return Mono.justOrEmpty(this.knownAccounts.getIfPresent(key))
                .switchIfEmpty(Mono.defer(() -> {
                    Instant asked = this.instantFactory.now();
                    return this.accounts.isAccountActive(tenant, remoteUserId)
                            .timeout(ACCOUNT_PATIENCE)
                            .map(active -> new Account(active, asked))
                            .doOnNext(account -> this.knownAccounts.put(key, account));
                }));
    }

    /** At most one write a minute for one token; a failure to write it refuses nothing. */
    private Mono<Void> used(Tenant tenant, PersonalToken token) {
        Instant now = this.instantFactory.now();
        Instant notAfter = now.minus(LAST_USE_PRECISION);
        if (token.lastUsed() != null && token.lastUsed().isAfter(notAfter)) {
            return Mono.empty();
        }
        return this.tokens.touch(tenant, token.id(), now, notAfter)
                .onErrorResume(e -> {
                    log.warn("The last use of personal token {} was not written: {}", token.id(), e.getClass().getName());
                    return Mono.empty();
                });
    }

    private InternalAuthentication authenticationOf(Tenant tenant, PersonalToken token, User user) {
        Instant now = this.instantFactory.now();
        // The value of this Jwt is not the token: nothing downstream may forward or print what was presented.
        Jwt jwt = Jwt.withTokenValue("graal-personal-token")
                .header("alg", "none")
                .issuer(ISSUER)
                .subject(user.getRemoteUserId())
                // The action log copies it: which token made a request, and so which one to revoke. The id is no secret.
                .claim("azp", "personal-token:" + token.id())
                .claim(TOKEN_CLAIM, token.id())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(60))
                .build();
        user.setPassword(null);
        return new InternalAuthentication(tenant.getId(), AuthenticationType.USER, user, jwt, List.of(), false, null);
    }

    // --- one's own tokens ---------------------------------------------------------------------------------------

    @Override
    public Mono<PersonalTokenView> create(Tenant tenant, Mono<NewPersonalToken> request) {
        return signedInOwner(tenant).flatMap(owner -> request
                .switchIfEmpty(Mono.error(() -> invalid("an empty body")))
                .flatMap(body -> create(tenant, owner, body)));
    }

    private Mono<PersonalTokenView> create(Tenant tenant, User owner, NewPersonalToken body) {
        String name = body.name() == null ? "" : body.name().strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > NAME_MAX_LENGTH
                || name.codePoints().anyMatch(Character::isISOControl)) {
            return Mono.error(invalid("name: 1 to " + NAME_MAX_LENGTH + " characters"));
        }
        if (body.scopes() == null || body.scopes().isEmpty()
                || body.scopes().stream().anyMatch(scope -> scope == null || !SCOPES.contains(scope))) {
            return Mono.error(invalid("scopes: one or more of " + String.join(", ", SCOPES)));
        }
        long most = this.maxLifetime.toDays();
        long days = body.days() == null ? Math.min(DEFAULT_DAYS, most) : body.days();
        if (days < 1 || days > most) {
            return Mono.error(invalid("days: 1 to " + most));
        }
        PersonalTokens.Generated generated = PersonalTokens.generate(tenant.getId());
        Instant now = this.instantFactory.now().truncatedTo(ChronoUnit.MICROS);
        PersonalToken token = new PersonalToken(tenant.getId(), generated.tokenId(), owner.getId(), owner.getRemoteUserId(), name,
                new LinkedHashSet<>(body.scopes()), generated.secretHash(), generated.lastFour(), now,
                now.plus(days, ChronoUnit.DAYS), null, null, null);
        return this.tokens.createIfFewer(token, this.maxPerUser)
                .flatMap(created -> created
                        ? AuditTrail.markExternalRef(name).thenReturn(PersonalTokenView.forOwner(token).withToken(generated.value()))
                        : Mono.error(new ConflictException(StandardErrorCodes.PERSONAL_TOKEN_LIMIT.getError(String.valueOf(this.maxPerUser)))));
    }

    @Override
    public Flux<PersonalTokenView> findOwn(Tenant tenant) {
        return signedInOwner(tenant)
                .flatMapMany(owner -> this.tokens.findOfUser(tenant, owner.getId(), this.instantFactory.now()))
                .map(PersonalTokenView::forOwner);
    }

    @Override
    public Mono<Void> revokeOwn(Tenant tenant, String tokenId) {
        return signedInOwner(tenant).flatMap(owner -> revoke(tenant, owner.getId(), tokenId, owner.getId()));
    }

    /**
     * The person signed in through the browser, a user of this organization: not a machine token, not a personal token,
     * not a platform administrator acting in another organization than theirs.
     */
    private Mono<User> signedInOwner(Tenant tenant) {
        return whenEnabled(Mono.defer(() -> ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> isBrowserSession(tenant, a))
                .map(a -> ((InternalAuthentication) a).getUser())
                .flatMap(caller -> this.users.findUserById(tenant, caller.getId()))
                .filter(user -> user.getRemoteUserId() != null && !user.getRemoteUserId().isBlank() && activeInDirectory(user))
                .switchIfEmpty(Mono.defer(() -> AuditTrail.markRefused()
                        .then(Mono.error(() -> new ForbiddenException(StandardErrorCodes.PERSONAL_TOKEN_BROWSER_ONLY.getError())))))));
    }

    static boolean isBrowserSession(Tenant tenant, Object authentication) {
        return authentication instanceof InternalAuthentication caller
                && caller.getType() == AuthenticationType.USER
                && caller.getUser() != null && caller.getUser().getId() != null
                && !SystemAuthentications.isSystem(caller)
                && caller.getPrincipal() instanceof Jwt jwt
                && !ISSUER.equals(jwt.getClaimAsString("iss"))
                && !"graal-internal-call".equals(jwt.getTokenValue())
                && tenant.getId().equals(caller.getTenantId())
                && (!caller.isAdmin() || SharedConstants.ADMIN_TENANT.equals(tenant.getId()));
    }

    // --- those of a user, for an administrator ----------------------------------------------------------------

    @Override
    public Flux<PersonalTokenView> findOfUser(Tenant tenant, String userId) {
        return whenEnabled(Mono.defer(() -> administrator(tenant,
                        this.tokens.findOfUser(tenant, userId, this.instantFactory.now())
                                .map(PersonalTokenView::forAdministrator).collectList())))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<Void> revokeOfUser(Tenant tenant, String userId, String tokenId) {
        return whenEnabled(Mono.defer(() -> administrator(tenant, ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> revoke(tenant, userId, tokenId,
                        String.valueOf(AbstractRbacService.principalIdOf((InternalAuthentication) a)))))));
    }

    private <T> Mono<T> administrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN, work);
    }

    private Mono<Void> revoke(Tenant tenant, String userId, String tokenId, String by) {
        return this.tokens.find(tenant, tokenId)
                .filter(token -> token.userId().equals(userId))
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.PERSONAL_TOKEN_NOT_FOUND.getError(tokenId))))
                .flatMap(token -> AuditTrail.markExternalRef(token.name())
                        .then(this.tokens.revoke(tenant, userId, tokenId, this.instantFactory.now(), by)));
    }

    private <T> Mono<T> whenEnabled(Mono<T> work) {
        return this.enabled ? work : Mono.error(() -> new FeatureDisabledException("personal-tokens"));
    }

    private static InternalException invalid(String what) {
        return StandardErrorCodes.PERSONAL_TOKEN_INVALID.wrapAsException(what);
    }
}
