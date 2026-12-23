package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KdcKeys;
import graal.systems.system.KdcPkinit;
import graal.systems.system.KerberosUserSso;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.KdcProxyMessage;
import graal.systems.system.KdcRateLimits;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import graal.systems.system.adapter.ManagedKdcRelayAdapter;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The managed Kerberos KDC of a tenant (lot KG1): one per tenant, deployed like a managed warehouse (ADR 0100). The ROOT key
 * (32 random bytes, hex) is sealed in the tenant's vault as a SYSTEM secret (the pattern of {@code DataWarehouseManager}'s
 * companion secret); graal-api opens it to write a keytab ({@link KdcKeys}) and the cluster receives it in the Secret of
 * the KDC. Every change of the list of principals is a patch of the KDC's Deployment (rolling update, no outage).
 */
@Slf4j
@Service
public class ManagedKdcManager implements ManagedKdcManagerInputPort {

    /** The 501 of a missing image or of disabled NetworkPolicies. */
    public static final String FEATURE = "kerberos.kdc";
    public static final String REALM_SUFFIX = ".GRAAL";
    static final String SECRET_LABEL = graal.systems.system.HeldSecrets.KDC_ROOT_LABEL;
    static final Duration RUN_ROLLOUT = Duration.ofSeconds(60);
    static final int RETRY_AFTER_SECONDS = 10;
    /** The most user principals a KDC serves in lot KG2 (ADR 0114 addendum). */
    static final int MAX_USERS = 500;

    private static final Pattern REALM = Pattern.compile("^[A-Z0-9][A-Z0-9.-]{0,62}$");
    /**
     * {@code service/host} in lowercase, except the {@code HTTP} service, admitted as is: SPNEGO (RFC 4559) asks for
     * {@code HTTP/<host>} in uppercase (Hadoop, curl --negotiate, browsers), and a Kerberos name is case
     * sensitive — an {@code http/…} keytab serves no client (bench K0, 2026-11-08).
     */
    private static final Pattern SERVICE_NAME = Pattern.compile("^(HTTP|[a-z][a-z0-9-]{0,30})/[a-z0-9][a-z0-9.-]{0,200}$");
    private static final List<String> RESERVED_PREFIXES = List.of("krbtgt", "kadmin", "kiprop", "k/m", "run/");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The routing key of the KKDCP relay: 128 bits in lower-case hex (lot KG2c). */
    static final Pattern PROXY_ID = Pattern.compile("^[0-9a-f]{32}$");
    /** The path of the relay under the public URL of graal-api. */
    public static final String KDC_PROXY_PATH = "/api/v1/kerberos/kdcproxy/";
    /** An origin (and an optional path prefix) in https: MIT's {@code kdc = https://…} knows no other scheme. */
    private static final Pattern PUBLIC_URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~-]+)*$");
    static final int RATE_RETRY_AFTER_SECONDS = 60;

    private final ManagedKdcRepositoryAdapter repository;
    private final ManagedKdcSchedulerAdapter scheduler;
    private final SecretManagerInputPort secrets;
    private final RbacService rbac;
    private final InstantFactory instantFactory;
    private final String issuerOrigin;
    /** The origins of {@code keycloak.issuers} (CSV), trailing slashes removed. */
    private final List<String> issuers;
    private final TenantRegistryAdapter tenants;
    private final ManagedKdcRelayAdapter relay;
    private final KerberosUserDirectoryAdapter directory;
    private final KdcRateLimits limits;
    /** {@code graal.kerberos.kdcproxy.public-url} once checked (https, no trailing slash), or null: no {@code proxy_url}. */
    private volatile String proxyPublicUrl;

    /** The constructor of the unit tests: no relay, no directory, no public URL, default rates. */
    public ManagedKdcManager(ManagedKdcRepositoryAdapter repository, ManagedKdcSchedulerAdapter scheduler, SecretManagerInputPort secrets,
                             RbacService rbac, InstantFactory instantFactory, String issuerOrigin) {
        this(repository, scheduler, secrets, rbac, instantFactory, issuerOrigin, null, null, null, "", KdcRateLimits.defaults());
    }

    public ManagedKdcManager(ManagedKdcRepositoryAdapter repository, ManagedKdcSchedulerAdapter scheduler, SecretManagerInputPort secrets,
                             RbacService rbac, InstantFactory instantFactory, String issuerOrigin, TenantRegistryAdapter tenants,
                             ManagedKdcRelayAdapter relay, KerberosUserDirectoryAdapter directory, String proxyPublicUrl, KdcRateLimits limits) {
        this.repository = repository;
        this.scheduler = scheduler;
        this.secrets = secrets;
        this.rbac = rbac;
        this.instantFactory = instantFactory;
        this.issuerOrigin = issuerOrigin;
        this.issuers = issuerOrigin == null ? List.of() : java.util.Arrays.stream(issuerOrigin.split(","))
                .map(String::trim).map(o -> o.replaceAll("/+$", "")).filter(o -> !o.isEmpty()).toList();
        this.tenants = tenants;
        this.relay = relay;
        this.directory = directory;
        this.limits = limits;
        setProxyPublicUrl(proxyPublicUrl);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ManagedKdcManager(ManagedKdcRepositoryAdapter repository, ManagedKdcSchedulerAdapter scheduler, SecretManagerInputPort secrets,
                             RbacService rbac, InstantFactory instantFactory, @Value("${keycloak.issuers:}") String issuerOrigin,
                             TenantRegistryAdapter tenants, ManagedKdcRelayAdapter relay, KerberosUserDirectoryAdapter directory,
                             @Value("${graal.kerberos.kdcproxy.public-url:}") String proxyPublicUrl,
                             @Value("${graal.kerberos.rate.me-per-minute:30}") int mePerMinute,
                             @Value("${graal.kerberos.rate.proxy-per-client-per-minute:60}") int proxyPerClient,
                             @Value("${graal.kerberos.rate.proxy-per-user-per-minute:60}") int proxyPerUser,
                             @Value("${graal.kerberos.rate.proxy-per-kdc-per-minute:600}") int proxyPerKdc,
                             @Value("${graal.kerberos.rate.proxy-global-per-minute:3000}") int proxyGlobal,
                             @Value("${graal.kerberos.rate.proxy-per-former-kdc-key-per-minute:60}") int proxyPerFormerKdcKey) {
        this(repository, scheduler, secrets, rbac, instantFactory, issuerOrigin, tenants, relay, directory, proxyPublicUrl,
                new KdcRateLimits(mePerMinute, proxyPerClient, proxyPerUser, proxyPerKdc, proxyGlobal, proxyPerFormerKdcKey));
    }

    /**
     * The public URL of graal-api that a workstation reaches ({@code graal.kerberos.kdcproxy.public-url}, by default the
     * console's: same host, the edge routes {@code /api} to graal-api). Not https, or not an origin: no {@code proxy_url},
     * the {@code krb5.conf} names the KDC inside the cluster (said once in the log).
     */
    public void setProxyPublicUrl(String value) {
        String url = value == null ? "" : value.trim().replaceAll("/+$", "");
        if (url.isEmpty()) {
            this.proxyPublicUrl = null;
        } else if (!PUBLIC_URL.matcher(url).matches()) {
            log.warn("graal.kerberos.kdcproxy.public-url is not an https URL without a query: no proxy_url is returned");
            this.proxyPublicUrl = null;
        } else {
            this.proxyPublicUrl = url;
        }
    }

    /**
     * {@code <public URL>/api/v1/kerberos/kdcproxy/<proxyId>}, or null. Since the review of DK1 (2026-12-06) the
     * {@code proxyId} rendered to a user is HIS ({@link ManagedKdcPrincipal#getProxyId()}), never the KDC's.
     */
    String proxyUrl(String proxyId) {
        String base = this.proxyPublicUrl;
        if (base == null || proxyId == null || !PROXY_ID.matcher(proxyId).matches()) {
            return null;
        }
        return base + KDC_PROXY_PATH + proxyId;
    }

    static String generateProxyId() {
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        return HexFormat.of().formatHex(id);
    }

    /**
     * The gestures a USER path makes on the cluster of its KDC (locate, patch, await): as the SYSTEM of the tenant. The right
     * of the caller is checked before (a human of the realm, {@code sso_users}); reading the infrastructure of the KDC is
     * not his ({@code /infrastructure/read}, which a member without assignment lacks: KG2b was refused there with a real
     * scheduler — the context test simulated it).
     */
    private <T> Mono<T> asSystem(Tenant tenant, Mono<T> work) {
        return SystemAuthentications.runAsSystem(work, tenant.getId(), this.issuerOrigin);
    }

    private static graal.systems.core.TooManyRequestsException rateLimited() {
        return new graal.systems.core.TooManyRequestsException(StandardErrorCodes.KERBEROS_RATE_LIMITED.getError(RATE_RETRY_AFTER_SECONDS),
                RATE_RETRY_AFTER_SECONDS);
    }

    private <T> Mono<T> asTenantAdmin(Tenant tenant, Mono<T> work) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN), work);
    }

    private <T> Flux<T> asTenantAdmin(Tenant tenant, Flux<T> work) {
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN), work);
    }

    /** A 404 named (the status of a {@link NothingWrittenException}), never an oracle on another tenant: the KDC is the caller's. */
    private static NothingWrittenException notFound(StandardErrorCodes code, Object... args) {
        return new NothingWrittenException(code.getError(args));
    }

    private Mono<ManagedKdc> existing(Tenant tenant) {
        return this.repository.findKdc(tenant.getId())
                .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND)));
    }

    // --- the KDC -------------------------------------------------------------------------------------------------------

    @Override
    public Mono<ManagedKdc> findKdc(Tenant tenant) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findKdc(tenant.getId())
                .flatMap(kdc -> this.scheduler.describe(tenant, kdc))
                // Lot DK1 : the persons it does not publish (name taken, invalid, cap), for the administrator.
                .flatMap(kdc -> this.repository.findUserIssues(tenant.getId(), kdc.getId()).collectList()
                        .map(issues -> {
                            kdc.setUserIssues(issues);
                            return kdc;
                        }))));
    }

    @Override
    public Mono<Boolean> hasKdc(Tenant tenant) {
        return this.repository.findKdc(tenant.getId()).hasElement();
    }

    @Override
    public Mono<ManagedKdc> locate(Tenant tenant) {
        return this.repository.findKdc(tenant.getId()).flatMap(kdc -> this.scheduler.locate(tenant, kdc));
    }

    /** The default realm: the tenant id in upper case, {@code [A-Z0-9.-]} only, suffix {@value #REALM_SUFFIX}, at most 63. */
    static String defaultRealm(String tenantId) {
        String base = tenantId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9.-]", "-").replaceAll("^[^A-Z0-9]+", "");
        int max = 63 - REALM_SUFFIX.length();
        if (base.length() > max) {
            base = base.substring(0, max);
        }
        base = base.replaceAll("[.-]+$", "");
        return (base.isEmpty() ? "TENANT" : base) + REALM_SUFFIX;
    }

    static String generateRoot() {
        byte[] root = new byte[32];
        RANDOM.nextBytes(root);
        return HexFormat.of().formatHex(root);
    }

    @Override
    public Mono<ManagedKdc> createKdc(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return body.defaultIfEmpty(Map.of()).flatMap(request -> {
                Object infrastructure = request.get("infrastructure_id");
                if (!(infrastructure instanceof String infrastructureId) || infrastructureId.isBlank()) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                Object asked = request.get("realm");
                if (asked != null && !(asked instanceof String)) {
                    return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException("realm"));
                }
                String realm = asked == null || ((String) asked).isBlank() ? defaultRealm(tenant.getId()) : ((String) asked).trim();
                if (!REALM.matcher(realm).matches()) {
                    return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException("realm must match ^[A-Z0-9][A-Z0-9.-]{0,62}$"));
                }
                ManagedKdc kdc = new ManagedKdc();
                kdc.setId(UUID.randomUUID().toString());
                kdc.setTenantId(tenant.getId());
                kdc.setInfrastructureId(infrastructureId.trim());
                kdc.setRealm(realm);
                // Second review of DK1 (2026-12-07): a new KDC has no key of its own for the relay (each user has his).
                kdc.setCreated(this.instantFactory.now());
                kdc.setUpdated(kdc.getCreated());
                return this.repository.findKdc(tenant.getId())
                        .flatMap(present -> Mono.<ManagedKdc>error(StandardErrorCodes.KERBEROS_KDC_ALREADY_EXISTS.conflict(present.getRealm())))
                        .switchIfEmpty(Mono.defer(() -> refuseDeclaredRealm(tenant, realm).then(Mono.defer(() -> create(tenant, kdc)))));
            });
        }));
    }

    /**
     * ADR 0114, lot K2 : the realms DECLARED by the tenant ({@code /kerberos/realms}); absent from the unit tests
     * that build
     * this manager by hand.
     */
    private graal.systems.system.adapter.KerberosIdentityRepositoryAdapter declaredRealms;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDeclaredRealms(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter declaredRealms) {
        this.declaredRealms = declaredRealms;
    }

    /**
     * The cross uniqueness of lot K2 (ADR 0114, plan K2/K3 §1.2): the realm of the managed KDC is never one the tenant
     * declares — the same name would name two KDCs in the {@code krb5.conf} of a run. 409, nothing created.
     */
    private Mono<Void> refuseDeclaredRealm(Tenant tenant, String realm) {
        if (this.declaredRealms == null) {
            return Mono.empty();
        }
        return this.declaredRealms.findRealmByName(tenant.getId(), realm)
                .flatMap(declared -> Mono.error(StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(realm)));
    }

    /**
     * Refusals first (scheduler), then the sealed root, the objects, the row. The cluster refuses: the sealed secret goes.
     * The row fails (a concurrent creation, unique tenant_id): the objects and the secret go, 409.
     */
    private Mono<ManagedKdc> create(Tenant tenant, ManagedKdc kdc) {
        String root = generateRoot();
        Secret secret = new Secret();
        secret.setName("Root key of the managed Kerberos KDC " + kdc.getRealm());
        secret.setDescription("Root key of the managed Kerberos KDC " + kdc.getRealm() + " (generated by graal, never shown)");
        secret.setLabels(Map.of(SECRET_LABEL, kdc.getId()));
        secret.setData(Base64.getEncoder().encodeToString(root.getBytes(StandardCharsets.US_ASCII)));
        return this.scheduler.prepare(tenant, kdc)
                .then(Mono.defer(() -> SystemAuthentications.runAsSystem(this.secrets.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin)))
                .flatMap(sealed -> {
                    kdc.setRootSecretId(sealed.getId());
                    return this.scheduler.create(tenant, kdc, root, List.of())
                            .then(Mono.defer(() -> this.repository.createKdc(kdc)))
                            .onErrorResume(e -> this.scheduler.delete(tenant, kdc)
                                    .onErrorResume(cleanup -> {
                                        log.error("Managed KDC {}: cluster objects not removed after the creation failure", kdc.getId(), cleanup);
                                        return Mono.empty();
                                    })
                                    .then(dropSecret(tenant, sealed.getId()))
                                    .then(Mono.error(e instanceof graal.systems.system.adapter.KerberosIdentityRepositoryAdapter.RealmNameTaken
                                            ? StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(kdc.getRealm())
                                            : isUniqueViolation(e) ? StandardErrorCodes.KERBEROS_KDC_ALREADY_EXISTS.conflict(kdc.getRealm()) : e)));
                })
                .flatMap(created -> this.scheduler.describe(tenant, created));
    }

    private static boolean isUniqueViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof io.r2dbc.spi.R2dbcDataIntegrityViolationException || String.valueOf(t.getMessage()).contains("uq_kerberos_kdc_tenant")) {
                return true;
            }
        }
        return false;
    }

    private Mono<Void> dropSecret(Tenant tenant, String secretId) {
        if (secretId == null) {
            return Mono.empty();
        }
        return this.secrets.internalDeleteHeldSecret(tenant, secretId)
                .onErrorResume(e -> {
                    log.error("Managed KDC: sealed secret {} not removed", secretId, e);
                    return Mono.empty();
                })
                .then();
    }

    @Override
    public Mono<Boolean> deleteKdc(Tenant tenant) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findKdc(tenant.getId())
                .flatMap(kdc -> this.scheduler.delete(tenant, kdc)
                        .then(Mono.defer(() -> this.repository.deleteKdc(tenant.getId(), kdc.getId())))
                        .then(Mono.defer(() -> dropSecret(tenant, kdc.getRootSecretId())))
                        .thenReturn(Boolean.TRUE))));
    }

    /**
     * {@code PATCH /kerberos/kdc}: {@code sso_users} only. The row first, then the Deployment (PKINIT on or off, a rollout
     * without outage; with it off, user principals leave the list, the image refusing them without PKINIT); a refused
     * patch puts the row back.
     */
    @Override
    public Mono<ManagedKdc> updateKdc(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return body.defaultIfEmpty(Map.of()).flatMap(request -> {
                for (String key : request.keySet()) {
                    if (!"sso_users".equals(key)) {
                        return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException("only sso_users can be changed, not " + cut(key)));
                    }
                }
                Object asked = request.get("sso_users");
                if (asked == null) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("sso_users"));
                }
                if (!(asked instanceof Boolean ssoUsers)) {
                    return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException("sso_users must be true or false"));
                }
                if (ssoUsers == kdc.isSsoUsers()) {
                    return this.scheduler.describe(tenant, kdc);
                }
                boolean before = kdc.isSsoUsers();
                return this.repository.setSsoUsers(tenant.getId(), kdc.getId(), ssoUsers, this.instantFactory.now())
                        .then(Mono.defer(() -> {
                            kdc.setSsoUsers(ssoUsers);
                            return patch(tenant, kdc);
                        }))
                        .onErrorResume(e -> {
                            kdc.setSsoUsers(before);
                            return this.repository.setSsoUsers(tenant.getId(), kdc.getId(), before, this.instantFactory.now())
                                    .onErrorResume(back -> {
                                        log.error("Managed KDC {}: sso_users not restored to {} after a refused patch", kdc.getId(), before, back);
                                        return Mono.empty();
                                    })
                                    .then(Mono.<List<ManagedKdcPrincipal>>error(e));
                        })
                        .doOnSuccess(list -> log.info("Managed KDC {}: sso_users = {}", kdc.getId(), ssoUsers))
                        .then(Mono.defer(() -> this.scheduler.describe(tenant, kdc)));
            });
        })));
    }

    private static String cut(String value) {
        String v = value.replaceAll("[^A-Za-z0-9_.-]", "?");
        return v.length() > 64 ? v.substring(0, 64) : v;
    }

    // --- the users (lot KG2b) ------------------------------------------------------------------------------------------

    /**
     * The human caller: its {@code sub}, its {@code preferred_username} — the user name of its KEYCLOAK account,
     * never the one
     * of graal's record, which a PATCH may change (review of DK1, 2026-12-06) — and the id of its record in graal.
     */
    record HumanCaller(String subject, String username, String userId) {
    }

    /**
     * The caller is a HUMAN user of the tenant's own realm: a USER token (console or CLI client, see the resolver), a user
     * of the tenant known to graal and not locked, not a platform administrator (a user of the realm {@code admin} has no
     * principal in a tenant's realm), the issuer of the tenant's realm, the {@code sub} of that user. Anything else —
     * agent, service account, Application, job identity, {@code client_credentials}, run token, gateway key — is 403.
     */
    /**
     * The issuer is EXACTLY {@code <origin>/realms/<realm of the tenant>} for one of the configured origins
     * ({@code keycloak.issuers}, as the resolver's validator); none configured: the path {@code /realms/<realm>} exactly.
     * Defense in depth — the resolver already gives a USER that is not {@code isAdmin} only to the tenant's realm.
     */
    static boolean issuedByTheTenantRealm(Jwt jwt, Tenant tenant, List<String> issuers) {
        if (jwt.getIssuer() == null || tenant.getRealm() == null) {
            return false;
        }
        String issuer = jwt.getIssuer().toString();
        if (issuers.isEmpty()) {
            return ("/realms/" + tenant.getRealm()).equals(jwt.getIssuer().getPath());
        }
        return issuers.stream().anyMatch(origin -> (origin + "/realms/" + tenant.getRealm()).equals(issuer));
    }

    private Mono<HumanCaller> humanCaller(Tenant tenant) {
        return humanCaller(tenant, this.issuers);
    }

    static Mono<HumanCaller> humanCaller(Tenant tenant, List<String> issuers) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .cast(InternalAuthentication.class)
                .flatMap(auth -> {
                    if (!AuthenticationType.USER.equals(auth.getType()) || auth.getUser() == null || auth.isAdmin()
                            || auth.getUser().isLocked() || !(auth.getPrincipal() instanceof Jwt jwt)
                            || !Objects.equals(auth.getTenantId(), tenant.getId()) || tenant.getRealm() == null
                            || !issuedByTheTenantRealm(jwt, tenant, issuers)
                            || jwt.getSubject() == null || jwt.getSubject().isBlank()
                            || !jwt.getSubject().equals(auth.getUser().getRemoteUserId())) {
                        return Mono.empty();
                    }
                    // Review of DK1 (2026-12-06): the token's preferred_username ONLY (the Keycloak account); without it,
                    // no name (400 KERBEROS_USER_NAME_INVALID) — never the user name of graal's record.
                    return Mono.just(new HumanCaller(jwt.getSubject(), jwt.getClaimAsString("preferred_username"), auth.getUser().getId()));
                })
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    /** The KDC of the caller's tenant, ready to issue to users: 404, then 501, then 409. */
    private Mono<ManagedKdc> ssoKdc(Tenant tenant) {
        return existing(tenant).flatMap(kdc -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            if (!kdc.isSsoUsers()) {
                return Mono.error(StandardErrorCodes.KERBEROS_SSO_USERS_DISABLED.conflict());
            }
            return Mono.just(kdc);
        });
    }

    private static Mono<String> candidateName(HumanCaller caller) {
        return Mono.justOrEmpty(KerberosUserSso.normalise(caller.username()))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_USER_NAME_INVALID.wrapAsException(
                        "it must give ^[a-z][a-z0-9._-]{0,63}$ once lower-cased (accents removed, the @ of an e-mail address as -, no other character rewritten)")));
    }

    /** The caller, then the rate of {@code me/*} (lot KG2c: {@code graal.kerberos.rate.me-per-minute} per tenant and {@code sub}). */
    private Mono<HumanCaller> rateLimitedHumanCaller(Tenant tenant) {
        return humanCaller(tenant).flatMap(caller -> this.limits.admitMe(tenant.getId(), caller.subject())
                ? Mono.just(caller) : Mono.error(rateLimited()));
    }

    @Override
    public Mono<ManagedKdcManagerInputPort.ClientConfig> clientConfig(Tenant tenant) {
        return rateLimitedHumanCaller(tenant).flatMap(caller -> ssoKdc(tenant).flatMap(kdc ->
                this.repository.findUserPrincipalBySubject(tenant.getId(), kdc.getId(), caller.subject())
                        .filter(p -> !p.isRetired())
                        // Review of DK1 (2026-12-06): the proxy_url carries the caller's OWN proxyId — its principal must
                        // exist. Without one yet (a newcomer between two rounds, or revoked by the directory and active
                        // again), its row is prepared here, as its certificate would (the next round, or its certificate,
                        // patches the KDC); a refusal (name taken, limit, revoked by an administrator) keeps the former
                        // answer: no proxy_url, and its certificate says why.
                        .switchIfEmpty(Mono.defer(() -> this.proxyPublicUrl == null ? Mono.<ManagedKdcPrincipal>empty() : prepare(tenant, kdc, caller)))
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(active -> active.map(p -> Mono.just(p.getName()))
                                .orElseGet(() -> this.repository.findUserPrincipalBySubject(tenant.getId(), kdc.getId(), caller.subject())
                                        .map(ManagedKdcPrincipal::getName)
                                        .switchIfEmpty(Mono.defer(() -> frozenOrCandidateName(tenant, caller))))
                                .flatMap(name -> asSystem(tenant, this.scheduler.locate(tenant, kdc))
                                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException(
                                                "the infrastructure of the KDC is no longer admitted")))
                                        .flatMap(located -> authorityPem(tenant, located).map(pem -> {
                                            String proxyUrl = proxyUrl(active.map(ManagedKdcPrincipal::getProxyId).orElse(null));
                                            return new ManagedKdcManagerInputPort.ClientConfig(located.getRealm(), located.kdcAddress(), proxyUrl, pem,
                                                    KerberosUserSso.krb5Conf(located.getRealm(), located.kdcAddress(), proxyUrl),
                                                    name + "@" + located.getRealm());
                                        }))))));
    }

    /**
     * The row of the caller's principal, created or put back (KG2b rules), WITHOUT the patch of {@code me/certificate}: the
     * KDC is marked "list to push" and the next round (or the caller's certificate) patches it. A named refusal of KG2b:
     * empty.
     */
    private Mono<ManagedKdcPrincipal> prepare(Tenant tenant, ManagedKdc kdc, HumanCaller caller) {
        return userPrincipal(tenant, kdc, caller)
                .flatMap(p -> this.repository.markPrincipalsPending(tenant.getId(), kdc.getId()).thenReturn(p))
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty());
    }

    /**
     * The PKINIT authority of a KDC (public: the anchor of every workstation), computed once per KDC and realm
     * (security
     * review of 2026-11-09: without a cache, every call opened the root key). A KDC created again has a new id.
     */
    private final Map<String, String> authorities = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 1000;
        }
    });

    private Mono<String> authorityPem(Tenant tenant, ManagedKdc kdc) {
        String key = kdc.getId() + "|" + kdc.getRootSecretId() + "|" + kdc.getRealm();
        String cached = this.authorities.get(key);
        if (cached != null) {
            return Mono.just(cached);
        }
        return root(tenant, kdc).map(root -> {
            String pem = new KdcPkinit(root).authorityPem(kdc.getRealm());
            this.authorities.put(key, pem);
            return pem;
        });
    }

    /** The Keycloak client of the CLI ({@code keycloak.cli-client-id}), the ONLY client a certificate is issued to. */
    private String cliClientId = "graal-cli";

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCliClientId(@Value("${keycloak.cli-client-id:graal-cli}") String value) {
        this.cliClientId = value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Review of KG2e (2026-11-09): a certificate is only issued to a CLI token ({@code azp} = the client
     * {@code graal-cli}). The console token ({@code graal-ui}, also that of the MCP connector) reads {@code
     * client-config}
     * but NEVER obtains a certificate: an XSS of the console, or an agent carrying this token, cannot forge a
     * ticket.
     * Neither a configured CLI, nor another client: 403, before the body.
     */
    static Mono<Void> issuedToTheCli(String cliClientId) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(InternalAuthentication.class::isInstance)
                .map(a -> ((InternalAuthentication) a).getPrincipal())
                .filter(Jwt.class::isInstance)
                .map(p -> ((Jwt) p).getClaimAsString("azp"))
                .filter(azp -> cliClientId != null && cliClientId.equals(azp))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.UNAUTHORIZED.wrapAsException("a token of the graal CLI")))
                .then();
    }

    @Override
    public Mono<ManagedKdcManagerInputPort.UserCertificate> issueCertificate(Tenant tenant, Mono<Map<String, Object>> body) {
        return issuedToTheCli(this.cliClientId).then(rateLimitedHumanCaller(tenant)).flatMap(caller -> ssoKdc(tenant).flatMap(kdc -> body.defaultIfEmpty(Map.of()).flatMap(request -> {
            Object raw = request.get("public_key");
            if (raw == null) {
                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("public_key"));
            }
            if (!(raw instanceof String value)) {
                return Mono.error(StandardErrorCodes.KERBEROS_PUBLIC_KEY_INVALID.wrapAsException("public_key must be a string"));
            }
            PublicKey publicKey;
            try {
                publicKey = KerberosUserSso.parsePublicKey(value);
            } catch (IllegalArgumentException e) {
                return Mono.error(StandardErrorCodes.KERBEROS_PUBLIC_KEY_INVALID.wrapAsException(e.getMessage()));
            }
            // Whatever else the body says (a principal, a name, a realm) is never read: the principal is the caller's.
            return userPrincipal(tenant, kdc, caller)
                    .flatMap(p -> asSystem(tenant, served(tenant, kdc, p.getName()))
                            // sso_users may have been turned off meanwhile: read again before signing.
                            .then(Mono.defer(() -> this.repository.findKdc(tenant.getId())))
                            .filter(fresh -> kdc.getId().equals(fresh.getId()) && fresh.isSsoUsers())
                            .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_SSO_USERS_DISABLED.conflict()))
                            .then(Mono.defer(() -> root(tenant, kdc)))
                            .map(root -> {
                                X509Certificate certificate = new KdcPkinit(root).issueClientCertificate(publicKey, p.getName(), kdc.getRealm(),
                                        KdcPkinit.MAX_CLIENT_VALIDITY);
                                log.info("Managed KDC {}: 5 min PKINIT certificate issued for {}@{}", kdc.getId(), p.getName(), kdc.getRealm());
                                return new ManagedKdcManagerInputPort.UserCertificate(p.getName() + "@" + kdc.getRealm(), KdcPkinit.pem(certificate),
                                        certificate.getNotAfter().toInstant());
                            }));
        })));
    }

    /** The name of the caller: the one frozen to its {@code sub} in the tenant (any KDC it ever had), else its user name. */
    private Mono<String> frozenOrCandidateName(Tenant tenant, HumanCaller caller) {
        return this.repository.findUserNameBySubject(tenant.getId(), caller.subject())
                .switchIfEmpty(Mono.defer(() -> candidateName(caller)));
    }

    /**
     * The principal FROZEN to the caller's {@code sub}: found in this KDC (revoked by an administrator: 409
     * {@code KERBEROS_USER_REVOKED}, never revived by its user), or created under the name frozen to the {@code sub} in the
     * TENANT (a KDC deleted then created again gives every user its former name back, and nobody else's) — else its
     * normalised user name, bound to it then. Refused when that name belongs to anyone else (another {@code sub}, a run or
     * service principal) or when the KDC already serves {@value #MAX_USERS} users.
     */
    private Mono<ManagedKdcPrincipal> userPrincipal(Tenant tenant, ManagedKdc kdc, HumanCaller caller) {
        Mono<ManagedKdcPrincipal> bySubject = this.repository.findUserPrincipalBySubject(tenant.getId(), kdc.getId(), caller.subject());
        return bySubject
                .flatMap(found -> !found.isRetired() ? Mono.just(found)
                        // Lot DK1 : revoked by the DIRECTORY (deactivated, locked or removed in graal) and back — the caller
                        // is an active user of the tenant (humanCaller) — put back now, under the cap, without waiting for
                        // the next round. Revoked by the administrator, or gone from Keycloak: 409, as before.
                        : ManagedKdcPrincipal.REVOKED_BY_DIRECTORY.equals(found.getRetiredReason())
                        // Review of DK1 (2026-12-06): the records of graal read AGAIN just before (the authentication may
                        // be older than a lock): every record of this sub unlocked, at least one.
                        ? stillActive(tenant, caller.subject())
                        .flatMap(active -> !active ? Mono.<ManagedKdcPrincipal>error(StandardErrorCodes.KERBEROS_USER_REVOKED.conflict(found.getName() + "@" + kdc.getRealm()))
                                : this.repository.restoreUserPrincipal(tenant.getId(), kdc.getId(), found.getId(), MAX_USERS))
                                .onErrorMap(ManagedKdcRepositoryAdapter.UserLimitReached.class,
                                        e -> StandardErrorCodes.KERBEROS_USER_LIMIT.conflict(MAX_USERS))
                                .doOnNext(restored -> log.info("Managed KDC {}: user principal {} restored, its user is active again",
                                        kdc.getId(), restored.getId()))
                                .switchIfEmpty(Mono.defer(() -> bySubject.filter(p -> !p.isRetired())))
                                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_USER_REVOKED.conflict(found.getName() + "@" + kdc.getRealm())))
                        : Mono.<ManagedKdcPrincipal>error(StandardErrorCodes.KERBEROS_USER_REVOKED.conflict(found.getName() + "@" + kdc.getRealm())))
                .switchIfEmpty(Mono.defer(() -> frozenOrCandidateName(tenant, caller).flatMap(name -> {
                    Mono<ManagedKdcPrincipal> taken = Mono.error(() -> StandardErrorCodes.KERBEROS_USER_NAME_TAKEN.conflict(name + "@" + kdc.getRealm()));
                    return this.repository.findPrincipalByName(tenant.getId(), kdc.getId(), name)
                            .flatMap(other -> taken)
                            // Review of DK1: nor the first component of a run or service principal (auth_to_local DEFAULT).
                            .switchIfEmpty(Mono.defer(() -> this.repository.nameShadowsAServicePrincipal(tenant.getId(), kdc.getId(), name)
                                    .flatMap(shadow -> shadow ? taken : Mono.<ManagedKdcPrincipal>empty())))
                            .switchIfEmpty(Mono.defer(() -> underCap(tenant, kdc)
                                    .then(this.repository.bindUserName(tenant.getId(), name, caller.subject(), this.instantFactory.now()))
                                    .filter(caller.subject()::equals)
                                    .switchIfEmpty(taken.cast(String.class))
                                    .then(Mono.defer(() -> {
                                        ManagedKdcPrincipal created = principal(kdc, name, ManagedKdcPrincipal.USER, null);
                                        created.setUserSubject(caller.subject());
                                        // Counted UNDER the lock of the KDC (lot KG2c): N concurrent creations never pass 500.
                                        return this.repository.createUserPrincipal(created, MAX_USERS)
                                                .onErrorMap(ManagedKdcRepositoryAdapter.UserLimitReached.class,
                                                        e -> StandardErrorCodes.KERBEROS_USER_LIMIT.conflict(MAX_USERS))
                                                // A concurrent creation: by the same sub (its row is read again) or of the same name.
                                                .switchIfEmpty(Mono.defer(() -> bySubject.filter(p -> name.equals(p.getName()) && !p.isRetired())
                                                        .switchIfEmpty(taken)));
                                    }))));
                })));
    }

    /**
     * Every record of graal whose {@code remoteUserId} is {@code subject} is unlocked, and there is at least one
     * (review of
     * DK1: two records may share a {@code sub}; one locked suffices to keep the principal revoked). Without the
     * users' bridge
     * (unit tests): true.
     */
    private Mono<Boolean> stillActive(Tenant tenant, String subject) {
        if (this.users == null) {
            return Mono.just(true);
        }
        return this.users.findUsers(tenant)
                .filter(u -> subject.equals(u.getRemoteUserId()))
                .collectList()
                .map(records -> !records.isEmpty() && records.stream().noneMatch(graal.systems.core.User::isLocked));
    }

    private Mono<Void> underCap(Tenant tenant, ManagedKdc kdc) {
        return this.repository.countActiveUserPrincipals(tenant.getId(), kdc.getId())
                .flatMap(count -> count >= MAX_USERS ? Mono.<Void>error(StandardErrorCodes.KERBEROS_USER_LIMIT.conflict(MAX_USERS)) : Mono.<Void>empty());
    }

    // --- the principals ------------------------------------------------------------------------------------------------

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipals(Tenant tenant) {
        return findPrincipals(tenant, false);
    }

    @Override
    public Flux<ManagedKdcPrincipal> findPrincipals(Tenant tenant, boolean includeRetired) {
        return asTenantAdmin(tenant, Flux.defer(() -> existing(tenant)
                .flatMapMany(kdc -> (includeRetired ? this.repository.findPrincipalsIncludingRetired(tenant.getId(), kdc.getId())
                        : this.repository.findPrincipals(tenant.getId(), kdc.getId())).map(p -> view(kdc, p)))));
    }

    /**
     * {@code POST /kerberos/kdc/principals/{id}/restore} (lot KG2c): a REVOKED user principal back in the KDC, under the cap
     * counted under the lock of the KDC, then the KDC patched (rolling update). An active user principal: returned as is
     * (idempotent). A run or service principal: 400. Unknown: 404.
     */
    @Override
    public Mono<ManagedKdcPrincipal> restorePrincipal(Tenant tenant, String principalId) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc ->
                this.repository.restoreUserPrincipal(tenant.getId(), kdc.getId(), principalId, MAX_USERS)
                        .onErrorMap(ManagedKdcRepositoryAdapter.UserLimitReached.class, e -> StandardErrorCodes.KERBEROS_USER_LIMIT.conflict(MAX_USERS))
                        .flatMap(restored -> {
                            log.info("Managed KDC {}: user principal {} restored by an administrator", kdc.getId(), restored.getId());
                            return patch(tenant, kdc).thenReturn(view(kdc, restored));
                        })
                        .switchIfEmpty(Mono.defer(() -> this.repository.findPrincipal(tenant.getId(), kdc.getId(), principalId)
                                .flatMap(active -> ManagedKdcPrincipal.USER.equals(active.getKind()) ? Mono.just(view(kdc, active))
                                        : Mono.<ManagedKdcPrincipal>error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException(
                                                "only a user principal is restored")))
                                .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_PRINCIPAL_NOT_FOUND, principalId))))))));
    }

    /** {@code principal} = name@REALM, for the response (not persisted). */
    static ManagedKdcPrincipal view(ManagedKdc kdc, ManagedKdcPrincipal p) {
        p.setPrincipal(p.getName() + "@" + kdc.getRealm());
        return p;
    }

    /** Null when admitted, otherwise why not. */
    static String serviceNameProblem(String name) {
        if (name == null || name.isBlank()) {
            return "name is required";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String prefix : RESERVED_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return "name " + prefix + "… is reserved";
            }
        }
        if (!SERVICE_NAME.matcher(name).matches()) {
            return "name must match ^(HTTP|[a-z][a-z0-9-]{0,30})/[a-z0-9][a-z0-9.-]{0,200}$ (service/host, without realm)";
        }
        return null;
    }

    @Override
    public Mono<ManagedKdcPrincipal> createPrincipal(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc -> body.defaultIfEmpty(Map.of()).flatMap(request -> {
            Object raw = request.get("name");
            String name = raw instanceof String s ? s.trim() : null;
            String problem = serviceNameProblem(name);
            if (problem != null) {
                return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException(problem));
            }
            ManagedKdcPrincipal principal = principal(kdc, name, ManagedKdcPrincipal.SERVICE, null);
            // Review of DK1 (2026-12-06): auth_to_local DEFAULT maps `x/host@REALM` and `x@REALM` to the same local user —
            // a service never takes the name of a person of this KDC.
            String first = name.substring(0, name.indexOf('/')).toLowerCase(Locale.ROOT);
            return this.repository.findPrincipalByName(tenant.getId(), kdc.getId(), first)
                    .filter(p -> ManagedKdcPrincipal.USER.equals(p.getKind()))
                    .flatMap(user -> Mono.<ManagedKdcPrincipal>error(StandardErrorCodes.KERBEROS_KDC_INVALID.conflict(
                            "principal " + name + ": " + first + " is the name of a user principal of this KDC")))
                    .switchIfEmpty(Mono.defer(() -> this.repository.createPrincipal(principal)))
                    .switchIfEmpty(Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.conflict("principal " + name + " exists")))
                    .flatMap(created -> patch(tenant, kdc).thenReturn(view(kdc, created)));
        }))));
    }

    private ManagedKdcPrincipal principal(ManagedKdc kdc, String name, String kind, String projectId) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(UUID.randomUUID().toString());
        p.setKdcId(kdc.getId());
        p.setTenantId(kdc.getTenantId());
        p.setName(name);
        p.setKind(kind);
        p.setProjectId(projectId);
        p.setKvno(1);
        p.setCreated(this.instantFactory.now());
        if (ManagedKdcPrincipal.USER.equals(kind)) {
            // Review of DK1 (2026-12-06): the user's own KKDCP routing key.
            p.setProxyId(generateProxyId());
        }
        return p;
    }

    /** The current list of the row, to the Deployment; the response does not wait for the rollout. */
    private Mono<List<ManagedKdcPrincipal>> patch(Tenant tenant, ManagedKdc kdc) {
        // sso_users read AGAIN (security review of 2026-11-09): a request begun before a PATCH sso_users=false must not
        // put PKINIT and the users back on the Deployment with the value it read at its start.
        // Lot KG3 : its trusts read again too — a principal added must never drop a trust from the Deployment. And the
        // whole read → render → patch runs under the lock of the KDC (KG3 review, no. 2): a JSON merge patch is
        // last-writer-wins, so without it a patch begun before the retirement of a trust could put it back in the pod.
        return this.repository.underKdcLock(kdc.getId(), Mono.defer(() -> this.repository.findKdc(tenant.getId())
                .filter(fresh -> kdc.getId().equals(fresh.getId()))
                .doOnNext(fresh -> {
                    kdc.setSsoUsers(fresh.isSsoUsers());
                    kdc.setTrustEntries(fresh.getTrustEntries());
                })
                .then(this.repository.findPrincipals(tenant.getId(), kdc.getId()).collectList())
                // Review of DK1 (2026-12-06, observed on dev): no more `touchKdc` here. This patch may run inside the
                // transaction of a run that creates its principal (runIdentity → served), held for the whole launch
                // (10-13 s measured on dev): the UPDATE of the KDC's row locked it that long, and the round of the leader
                // (`users_synced_at`) fell on lock_timeout (55P03) at every launch. `updated` is the change of the KDC
                // itself (sso_users), no longer of its list.
                .flatMap(list -> this.scheduler.updatePrincipals(tenant, kdc, list).thenReturn(list))))
                // Review of DK1: a refused patch leaves the KDC "list to push", read by every round of the leader (any
                // leader): the next one pushes it again. Best effort — the caller gets the error of the patch.
                .onErrorResume(e -> this.repository.markPrincipalsPending(tenant.getId(), kdc.getId())
                        .onErrorResume(mark -> Mono.empty())
                        .then(Mono.error(e)));
    }

    @Override
    public Mono<Boolean> deletePrincipal(Tenant tenant, String principalId) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc ->
                this.repository.findPrincipal(tenant.getId(), kdc.getId(), principalId)
                        // Review of DK1 (2026-12-06, blocking): a user principal ALREADY revoked (by the directory) is the
                        // administrator's from now on — before, 404 and nothing written, and the round put it back at the
                        // person's reactivation. Out of the KDC already: no patch.
                        .switchIfEmpty(Mono.defer(() -> this.repository.findPrincipalIncludingRetired(tenant.getId(), kdc.getId(), principalId)
                                .filter(p -> ManagedKdcPrincipal.USER.equals(p.getKind()) && p.isRetired())))
                        .flatMap(p -> this.repository.deletePrincipal(tenant.getId(), kdc.getId(), p.getId())
                                .then(Mono.defer(() -> p.isRetired() ? Mono.empty() : patch(tenant, kdc)))
                                .doOnSuccess(done -> {
                                    if (p.isRetired()) {
                                        log.info("Managed KDC {}: user principal {} already revoked ({}), now revoked by an administrator",
                                                kdc.getId(), p.getId(), p.revokedBy());
                                    }
                                })
                                .thenReturn(Boolean.TRUE)))));
    }

    @Override
    public Mono<ManagedKdcPrincipal> rotatePrincipal(Tenant tenant, String principalId) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc ->
                this.repository.rotatePrincipal(tenant.getId(), kdc.getId(), principalId)
                        .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_PRINCIPAL_NOT_FOUND, principalId)))
                        .flatMap(rotated -> patch(tenant, kdc).thenReturn(view(kdc, rotated))))));
    }

    @Override
    public Mono<byte[]> keytab(Tenant tenant, String principalId) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc ->
                this.repository.findPrincipal(tenant.getId(), kdc.getId(), principalId)
                        .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_PRINCIPAL_NOT_FOUND, principalId)))
                        .flatMap(p -> {
                            if (!ManagedKdcPrincipal.SERVICE.equals(p.getKind())) {
                                return Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException(
                                        ManagedKdcPrincipal.USER.equals(p.getKind()) ? "a user principal has no key (PKINIT only)"
                                                : "the keytab of a run principal is never downloaded"));
                            }
                            return root(tenant, kdc).map(root -> KdcKeys.keytab(root, kdc.getRealm(), p.getName(), p.getKvno()));
                        }))));
    }

    // --- the cross-realm trusts (lot KG3) ------------------------------------------------------------------------------

    /** The 501 of a trust in the direction managed realm → partner: not proven (Samba AD 4.20.6 refuses it), not offered. */
    public static final String FEATURE_OUTBOUND = "kerberos.trust.outbound";
    private static final List<String> TRUST_FIELDS = List.of("partner_realm", "direction");
    private static final String KEEP_PREVIOUS = "keep_previous";

    @Override
    public Flux<graal.systems.system.ManagedKdcTrust> findTrusts(Tenant tenant) {
        return asTenantAdmin(tenant, Flux.defer(() -> existing(tenant)
                .flatMapMany(kdc -> this.repository.findTrusts(tenant.getId(), kdc.getId()).doOnNext(t -> t.setRealm(kdc.getRealm())))));
    }

    /**
     * {@code POST /kerberos/kdc/trusts}: under {@code /tenant/admin}, then 404 (no KDC), 501 (no image), the body. The row
     * (its kvno under the lock of the KDC: never one this partner had), then the Deployment (rolling update); a refused
     * patch RETIRES the row (its kvno is burnt, its password never shown). The password is computed last, from the root key.
     */
    @Override
    public Mono<ManagedKdcManagerInputPort.TrustSecret> createTrust(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return body.defaultIfEmpty(Map.of()).flatMap(request -> {
                for (String key : request.keySet()) {
                    if (!TRUST_FIELDS.contains(key)) {
                        return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("unknown field " + cut(key)));
                    }
                }
                Object direction = request.get("direction");
                if (direction != null && !(direction instanceof String)) {
                    return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("direction must be in, out or both"));
                }
                if ("out".equals(direction) || "both".equals(direction)) {
                    // Measured (ADR 0114, KG3): Samba AD 4.20.6 refuses any referral TGT from an MIT realm; Windows not verified.
                    return Mono.error(new FeatureDisabledException(FEATURE_OUTBOUND));
                }
                if (direction != null && !graal.systems.system.ManagedKdcTrust.IN.equals(direction)) {
                    return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("direction must be in, out or both"));
                }
                Object partner = request.get("partner_realm");
                if (partner == null) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("partner_realm"));
                }
                String problem = partner instanceof String p ? graal.systems.system.KerberosTrusts.partnerProblem(kdc.getRealm(), p.trim())
                        : "partner_realm must be a string";
                if (problem != null) {
                    return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException(problem));
                }
                graal.systems.system.ManagedKdcTrust trust = new graal.systems.system.ManagedKdcTrust();
                trust.setId(UUID.randomUUID().toString());
                trust.setKdcId(kdc.getId());
                trust.setTenantId(tenant.getId());
                trust.setPartnerRealm(((String) partner).trim());
                trust.setDirection(graal.systems.system.ManagedKdcTrust.IN);
                trust.setCreated(this.instantFactory.now());
                trust.setUpdated(trust.getCreated());
                return this.repository.createTrust(trust, graal.systems.system.ManagedKdcTrust.MAX_TRUSTS)
                        .onErrorMap(ManagedKdcRepositoryAdapter.TrustLimitReached.class,
                                e -> StandardErrorCodes.KERBEROS_TRUST_LIMIT.conflict(graal.systems.system.ManagedKdcTrust.MAX_TRUSTS))
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_TRUST_ALREADY_EXISTS.conflict(trust.getPartnerRealm())))
                        .flatMap(created -> patch(tenant, kdc)
                                .onErrorResume(e -> this.repository.retireTrust(tenant.getId(), kdc.getId(), created.getId(), this.instantFactory.now())
                                        .onErrorResume(back -> {
                                            log.error("Managed KDC {}: trust {} not removed after a refused patch", kdc.getId(), created.getId(), back);
                                            return Mono.empty();
                                        })
                                        .then(Mono.error(e)))
                                .then(Mono.defer(() -> trustSecret(tenant, kdc, created))))
                        .doOnSuccess(s -> log.info("Managed KDC {}: trust {} added (partner {}, kvno {})", kdc.getId(),
                                trust.getId(), trust.getPartnerRealm(), trust.getKvno()));
            });
        })));
    }

    /**
     * The trust leaves the row, then the Deployment. A refused patch puts the row back (KG3 review, no. 1): a revocation that
     * did not reach the KDC stays listed, and the DELETE can be played again — never "gone from the API, alive in the pod".
     */
    @Override
    public Mono<Boolean> deleteTrust(Tenant tenant, String trustId) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return this.repository.retireTrust(tenant.getId(), kdc.getId(), trustId, this.instantFactory.now())
                    .filter(Boolean::booleanValue)
                    .flatMap(retired -> patch(tenant, kdc)
                            .onErrorResume(e -> this.repository.unretireTrust(tenant.getId(), kdc.getId(), trustId)
                                    .onErrorResume(back -> {
                                        log.error("Managed KDC {}: trust {} not restored after a refused patch", kdc.getId(), trustId, back);
                                        return Mono.empty();
                                    })
                                    .then(Mono.error(e)))
                            .thenReturn(Boolean.TRUE))
                    .doOnNext(r -> log.info("Managed KDC {}: trust {} removed", kdc.getId(), trustId));
        })));
    }

    /**
     * {@code POST /kerberos/kdc/trusts/{id}/rotate}: kvno + 1, the password of the new kvno returned once. {@code keep_previous}
     * (true by default): the KDC still accepts kvno - 1 until the next rotation — the AD keeps working until its administrator
     * sets the new one; false (a leak): only the new one.
     */
    @Override
    public Mono<ManagedKdcManagerInputPort.TrustSecret> rotateTrust(Tenant tenant, String trustId, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> existing(tenant).flatMap(kdc -> {
            if (this.scheduler.unavailable() != null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            return body.defaultIfEmpty(Map.of()).flatMap(request -> {
                for (String key : request.keySet()) {
                    if (!KEEP_PREVIOUS.equals(key)) {
                        return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("unknown field " + cut(key)));
                    }
                }
                Object keep = request.getOrDefault(KEEP_PREVIOUS, Boolean.TRUE);
                if (!(keep instanceof Boolean keepPrevious)) {
                    return Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("keep_previous must be true or false"));
                }
                // The keys before the rotation: a refused patch puts them back (KG3 review, no. 6), the API and the pod agree.
                return this.repository.findTrust(tenant.getId(), kdc.getId(), trustId)
                        .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_TRUST_NOT_FOUND, trustId)))
                        .flatMap(before -> this.repository.rotateTrust(tenant.getId(), kdc.getId(), trustId, keepPrevious, this.instantFactory.now())
                                .switchIfEmpty(Mono.error(() -> notFound(StandardErrorCodes.KERBEROS_TRUST_NOT_FOUND, trustId)))
                                .flatMap(rotated -> patch(tenant, kdc)
                                        .onErrorResume(e -> this.repository.setTrustKeys(tenant.getId(), kdc.getId(), trustId,
                                                        before.getKvno(), before.getPreviousKvno())
                                                .onErrorResume(back -> {
                                                    log.error("Managed KDC {}: keys of trust {} not restored after a refused patch",
                                                            kdc.getId(), trustId, back);
                                                    return Mono.empty();
                                                })
                                                .then(Mono.error(e)))
                                        .then(Mono.defer(() -> trustSecret(tenant, kdc, rotated)))))
                        .doOnSuccess(s -> log.info("Managed KDC {}: trust {} rotated (kvno {}, previous one kept: {})", kdc.getId(), trustId,
                                s == null ? null : s.trust().getKvno(), keepPrevious));
            });
        })));
    }

    /**
     * The password of the trust at its kvno (derived, never stored), and the fragment of krb5.conf of the partner's clients:
     * the KDC INSIDE the cluster, never the KKDCP relay (KG3 review, no. 4: the fragment lands in the krb5.conf of every
     * workstation of the AD, and the proxyId it would carry opens the whole KDC from the Internet).
     */
    private Mono<ManagedKdcManagerInputPort.TrustSecret> trustSecret(Tenant tenant, ManagedKdc kdc, graal.systems.system.ManagedKdcTrust trust) {
        trust.setRealm(kdc.getRealm());
        return root(tenant, kdc).flatMap(root -> asSystem(tenant, this.scheduler.locate(tenant, kdc))
                .map(located -> graal.systems.system.KerberosTrusts.partnerKrb5Conf(kdc.getRealm(), trust.getPartnerRealm(),
                        located.kdcAddress()))
                .defaultIfEmpty("")
                .map(conf -> new ManagedKdcManagerInputPort.TrustSecret(trust,
                        KdcKeys.trustPassword(root, kdc.getRealm(), trust.getPartnerRealm(), trust.getKvno()), conf.isEmpty() ? null : conf)));
    }

    /** The root key, opened as SYSTEM from the tenant's vault. */
    private Mono<String> root(Tenant tenant, ManagedKdc kdc) {
        return this.secrets.internalOpenHeldSecret(tenant, kdc.getRootSecretId())
                .map(secret -> new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.US_ASCII).trim())
                .switchIfEmpty(Mono.error(StandardErrorCodes.KERBEROS_KDC_INVALID.wrapAsException("the root key of the KDC is missing")));
    }

    // --- the runs ------------------------------------------------------------------------------------------------------

    @Override
    public Mono<ManagedKdcManagerInputPort.RunIdentity> runIdentity(Tenant tenant, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("project_id"));
        }
        String name = "run/" + projectId;
        return this.repository.findKdc(tenant.getId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException()))
                .flatMap(kdc -> {
                    if (this.scheduler.unavailable() != null) {
                        return Mono.error(new FeatureDisabledException(FEATURE));
                    }
                    return this.repository.findPrincipalByName(tenant.getId(), kdc.getId(), name)
                            .switchIfEmpty(Mono.defer(() -> this.repository.createPrincipal(principal(kdc, name, ManagedKdcPrincipal.RUN, projectId))
                                    .switchIfEmpty(Mono.defer(() -> this.repository.findPrincipalByName(tenant.getId(), kdc.getId(), name)))))
                            .flatMap(p -> served(tenant, kdc, name)
                                    .then(Mono.defer(() -> this.scheduler.describe(tenant, kdc)))
                                    .then(Mono.defer(() -> root(tenant, kdc)))
                                    .map(root -> runIdentity(kdc, name, KdcKeys.keytab(root, kdc.getRealm(), name, p.getKvno()))));
                });
    }

    /**
     * The KDC serves the current list (with {@code name}): already rolled out, or patched then awaited (≤ 60 s). A concurrent
     * patch from an older list is caught once: the list is read again and patched again. Otherwise 503.
     */
    private Mono<Void> served(Tenant tenant, ManagedKdc kdc, String name) {
        Duration half = RUN_ROLLOUT.dividedBy(2);
        Mono<Boolean> patchAndAwait = Mono.defer(() -> patch(tenant, kdc)
                .flatMap(list -> this.scheduler.awaitPrincipals(tenant, kdc, list, half)));
        return this.repository.findPrincipals(tenant.getId(), kdc.getId()).collectList()
                .flatMap(list -> this.scheduler.awaitPrincipals(tenant, kdc, list, Duration.ofSeconds(1)))
                .flatMap(ready -> ready ? Mono.just(true) : patchAndAwait)
                .flatMap(ready -> ready ? Mono.just(true) : patchAndAwait)
                .flatMap(ready -> Objects.equals(ready, Boolean.TRUE) ? Mono.<Void>empty()
                        : Mono.error(new ServiceUnavailableException(StandardErrorCodes.KERBEROS_KDC_NOT_READY.getError(name), RETRY_AFTER_SECONDS)));
    }

    private static ManagedKdcManagerInputPort.RunIdentity runIdentity(ManagedKdc kdc, String name, byte[] keytab) {
        return new ManagedKdcManagerInputPort.RunIdentity(name + "@" + kdc.getRealm(), kdc.getRealm(), kdc.kdcAddress(),
                Base64.getEncoder().encodeToString(keytab));
    }

    // --- the KKDCP relay (lot KG2c) ------------------------------------------------------------------------------------

    /** The uniform refusal of the relay: unknown {@code proxyId}, KDC gone, {@code sso_users} false, another realm. */
    private static NothingWrittenException notServed() {
        return new NothingWrittenException(StandardErrorCodes.KERBEROS_KDC_PROXY_NOT_FOUND.getError());
    }

    /**
     * {@code POST /kerberos/kdcproxy/{proxyId}}, ANONYMOUS like any KKDCP (MS-KKDCP): in this order, so that nothing tells
     * whether a {@code proxyId} exists —
     * <ol>
     *   <li>the rate of the client address: 429;</li>
     *   <li>the feature (no image, NetworkPolicies off): 501 {@code kerberos.kdc}, the same for every {@code proxyId};</li>
     *   <li>the envelope ({@link KdcProxyMessage}, DER only, the Kerberos message never decoded): 400, before any lookup;</li>
     *   <li>the KDC of THIS {@code proxyId} only, if it issues to users ({@code sso_users}) and if {@code target-domain} is its
     *       realm, on an infrastructure still admitted and on graal-api's cluster: otherwise 404
     *       {@code KERBEROS_KDC_PROXY_NOT_FOUND}, the same answer for every case (an unknown id is counted in the budget of
     *       the unknown ones of the replica, a known one in ITS KDC's: 429 beyond);</li>
     *   <li>the exchange with the Service graal computed ({@link ManagedKdcSchedulerAdapter#relayAddress}, never an address of
     *       the request), bounded: 502 {@code KERBEROS_KDC_UNREACHABLE}; the reply framed again (DER).</li>
     * </ol>
     */
    @Override
    public Mono<byte[]> relay(String proxyId, String clientKey, byte[] body) {
        return Mono.defer(() -> {
            if (!this.limits.admitClient(clientKey == null ? KdcRateLimits.UNIDENTIFIED : clientKey)) {
                return Mono.error(rateLimited());
            }
            if (this.scheduler.unavailable() != null || this.relay == null || this.tenants == null) {
                return Mono.error(new FeatureDisabledException(FEATURE));
            }
            KdcProxyMessage.Request request;
            try {
                request = KdcProxyMessage.decode(body);
            } catch (KdcProxyMessage.Invalid e) {
                return Mono.error(StandardErrorCodes.KERBEROS_KDC_PROXY_MESSAGE_INVALID.wrapAsException(e.getMessage()));
            }
            Mono<ManagedKdcSchedulerAdapter.KdcAddress> notServed = Mono.defer(() -> this.limits.admitUnknown()
                    ? Mono.error(notServed()) : Mono.error(rateLimited()));
            if (proxyId == null || !PROXY_ID.matcher(proxyId).matches()) {
                return notServed.then(Mono.<byte[]>empty());
            }
            return servedBy(proxyId, request)
                    .switchIfEmpty(notServed)
                    .flatMap(address -> this.relay.exchange(address.host(), address.port(), request.framed()))
                    .map(reply -> {
                        try {
                            return KdcProxyMessage.encodeReply(reply);
                        } catch (KdcProxyMessage.Invalid e) {
                            log.debug("KKDCP relay: malformed KDC response ({})", e.getMessage());
                            throw StandardErrorCodes.KERBEROS_KDC_UNREACHABLE.badGateway();
                        }
                    });
        });
    }

    /**
     * The address a {@code proxyId} is relayed to, or empty (the uniform 404). Review of DK1 (2026-12-06),
     * enumeration:
     * <ul>
     *   <li>the {@code proxyId} of a USER (its active principal, {@link ManagedKdcPrincipal#getProxyId()}, renewed
     *     at each
     *       revocation and restoration): its KDC, if it issues to users and {@code target-domain} is its realm; an
     *       AS-REQ
     *       must name THAT principal ({@code cname} read in the DER, {@link KdcProxyMessage.Request#asReqClient()})
     *       and
     *       carry no FAST armor (padata 136, second review of DK1, 2026-12-07: MIT would replace the outer request
     *       by the
     *       encrypted inner one, whose {@code cname} graal cannot read) — any other, or none readable, is the same
     *       404,
     *       never relayed (the KDC tells "unknown" from "pre-authentication required": that was the oracle). A
     *       TGS-REQ
     *       passes (it needs a TGT, which Kerberos checks). The name is checked BEFORE any budget of the user or of
     *       the KDC
     *       (second review, no. 5): a refused AS-REQ is counted with the unknown ones ({@code proxy-global}) only.
     *       Budgets:
     *       the user's ({@code proxy-per-user}), then its KDC's ({@code proxy-per-kdc}, all its users
     *       together);</li>
     *   <li>the former {@code proxyId} of the KDC (KG2c, still in the {@code krb5.conf} of a workstation until its
     *     next
     *       {@code graal kinit}, which reads {@code client-config} again): TGS-REQ ONLY — the tickets already issued
     *       keep
     *       working, no AS-REQ (no name tried) goes through it — and only until its deadline
     *       ({@code s_system.kerberos_kdc.proxy_id_until}, compared with the clock of PostgreSQL by the lookup; then
     *       the
     *       leader sets the key to NULL). Second review of DK1 (2026-12-07): a budget of its OWN per KDC
     *       ({@code proxy-per-former-kdc-key}, 60/min), outside the KDC's — ten addresses sending TGS-REQ by that
     *       key no
     *       longer exhaust the budget of the KDC's users.</li>
     * </ul>
     */
    private Mono<ManagedKdcSchedulerAdapter.KdcAddress> servedBy(String proxyId, KdcProxyMessage.Request request) {
        return this.repository.findActiveUserPrincipalByProxyId(proxyId)
                .filter(p -> proxyId.equals(p.getProxyId()) && ManagedKdcPrincipal.USER.equals(p.getKind()) && !p.isRetired())
                .flatMap(p -> this.repository.findKdc(p.getTenantId())
                        .filter(kdc -> kdc.getId().equals(p.getKdcId()) && kdc.isSsoUsers() && request.targetDomain().equals(kdc.getRealm()))
                        .flatMap(kdc -> {
                            if (request.asReq() && !request.asReqClient().map(c -> c.is(p.getName(), kdc.getRealm())).orElse(false)) {
                                return Mono.empty();
                            }
                            if (!this.limits.admitUser(proxyId) || !this.limits.admitKdc(kdc.getId())) {
                                return Mono.error(rateLimited());
                            }
                            return relayAddress(kdc);
                        })
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty()))
                .switchIfEmpty(Mono.defer(() -> (this.keepFormerKdcKeys ? this.repository.findKdcByProxyIdIgnoringDeadline(proxyId)
                                : this.repository.findKdcByProxyId(proxyId))
                        .filter(kdc -> proxyId.equals(kdc.getProxyId()) && kdc.isSsoUsers() && request.targetDomain().equals(kdc.getRealm())
                                && !request.asReq())
                        .flatMap(kdc -> this.limits.admitFormerKdcKey(kdc.getId()) ? relayAddress(kdc) : Mono.error(rateLimited()))
                        .map(java.util.Optional::of)))
                .flatMap(Mono::justOrEmpty);
    }

    /**
     * {@code graal.kerberos.kdcproxy.former-kdc-key} (second review of DK1, 2026-12-07): {@code deadline} (default) — the
     * former {@code proxyId} of a KDC relays TGS-REQ until {@code proxy_id_until}, then the leader sets it to NULL;
     * {@code keep} — no deadline, never retired: the KKDCP path of the Windows workstations of an AD in trust (GPO
     * {@code KdcProxy\ProxyServers}, ADR 0114 precision of 2026-12-04), which send the managed realm TGS-REQ only through
     * that key. To set BEFORE the deadline: a key set to NULL does not come back.
     */
    private volatile boolean keepFormerKdcKeys;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFormerKdcKey(@Value("${graal.kerberos.kdcproxy.former-kdc-key:deadline}") String value) {
        String mode = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!mode.isEmpty() && !"deadline".equals(mode) && !"keep".equals(mode)) {
            throw new IllegalArgumentException("graal.kerberos.kdcproxy.former-kdc-key must be deadline or keep, not " + value);
        }
        this.keepFormerKdcKeys = "keep".equals(mode);
    }

    /** How long the address of a KDC (or its absence) is kept: the relay is anonymous, the cluster is not asked each time. */
    static final Duration RELAY_ADDRESS_TTL = Duration.ofSeconds(30);

    private record CachedAddress(java.util.Optional<ManagedKdcSchedulerAdapter.KdcAddress> address, long until) {
    }

    private final Map<String, CachedAddress> relayAddresses = new java.util.concurrent.ConcurrentHashMap<>();

    /** Forgets the addresses kept by the relay (the tests, which give the same KDC another address). */
    public void forgetRelayAddresses() {
        this.relayAddresses.clear();
    }

    /**
     * The address of the Service of the KDC, asked as the SYSTEM of ITS tenant (the infrastructure re-read under the rule of
     * its creation), kept {@link #RELAY_ADDRESS_TTL} (review KG2c n° 5-6 : no re-read of the infrastructure nor of its
     * kubeconfig, and no warning, per anonymous request). Keyed by the KDC id: a KDC created again has another one.
     */
    private Mono<ManagedKdcSchedulerAdapter.KdcAddress> relayAddress(ManagedKdc kdc) {
        CachedAddress cached = this.relayAddresses.get(kdc.getId());
        if (cached != null && cached.until() > System.nanoTime()) {
            return Mono.justOrEmpty(cached.address());
        }
        return this.tenants.findTenantById(kdc.getTenantId())
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty())
                .filter(tenant -> kdc.getTenantId().equals(tenant.getId()))
                .flatMap(tenant -> asSystem(tenant, this.scheduler.relayAddress(tenant, kdc)))
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .doOnNext(address -> {
                    if (this.relayAddresses.size() > 10_000) {
                        this.relayAddresses.clear();
                    }
                    this.relayAddresses.put(kdc.getId(), new CachedAddress(address, System.nanoTime() + RELAY_ADDRESS_TTL.toNanos()));
                })
                .flatMap(Mono::justOrEmpty);
    }

    // --- the principals of the persons, created in advance (lot DK1, ADR 0125) -----------------------------------------

    /** The users of graal (the iam bridge, under the identity of the former internal call); absent from the unit tests. */
    private graal.systems.system.adapter.UserRepositoryAdapter users;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsers(graal.systems.system.adapter.UserRepositoryAdapter users) {
        this.users = users;
    }

    /**
     * How long ONE KDC may take in a round (review of DK1, 2026-12-06, {@code
     * graal.kerberos.kdc.user-sync.kdc-timeout}):
     * beyond, it is abandoned for this round — a stuck patch or a slow cluster no longer holds the round of the
     * other
     * tenants — and its list stays "to push" for the next one.
     */
    private Duration userSyncKdcTimeout = Duration.ofSeconds(30);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUserSyncKdcTimeout(@Value("${graal.kerberos.kdc.user-sync.kdc-timeout:PT30S}") Duration value) {
        this.userSyncKdcTimeout = value == null || value.isZero() || value.isNegative() ? Duration.ofSeconds(30) : value;
    }

    /** From this many consecutive failed rounds (or patches) of a KDC on this leader: WARN; before, INFO (transient). */
    static final int WARN_AFTER_ROUNDS = 3;
    /** Consecutive failed rounds per KDC, on this leader (lost with it: the "list to push" is in the row). */
    private final Map<String, Integer> failedRounds = new java.util.concurrent.ConcurrentHashMap<>();
    /** Consecutive refused patches per KDC, on this leader. */
    private final Map<String, Integer> failedPatches = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * The subjects of the accounts a PLATFORM administrator gets in a tenant's realm through the broker {@code
     * admin} (review
     * of DK1): never a person of the tenant, never a principal created in advance. Read once per leader.
     */
    private final java.util.Set<String> notPersons = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * A person a KDC follows: the records of graal of ONE account of the realm of the tenant ({@code remoteUserId} =
     * the
     * {@code sub} of its tokens), grouped by {@code sub} (review of DK1: two records may share a {@code sub}; ONE
     * locked
     * suffices to make the person inactive). Agents, Applications and job identities have no record. A platform
     * administrator authenticated through the broker {@code admin} has none in the tenant in the ordinary path
     * (its record is the platform tenant's); the account of that broker in the realm is excluded when graal would
     * create its
     * principal ({@link #notPersons}). {@code username} is the record's, for nothing but the tests: the NAME of a
     * principal
     * is the user name of the Keycloak account.
     */
    record Person(String userId, String subject, String username, boolean active, java.time.Instant created) {
    }

    /**
     * The persons of {@code users}, one per {@code sub}, first arrived first ({@code created}, then id): the first one keeps
     * a name in conflict. A person is active when NONE of its records is locked; its id is its oldest record's.
     */
    static List<Person> persons(List<graal.systems.core.User> users) {
        Map<String, List<graal.systems.core.User>> bySubject = new java.util.LinkedHashMap<>();
        for (graal.systems.core.User u : users) {
            if (u.getRemoteUserId() != null && !u.getRemoteUserId().isBlank() && u.getId() != null) {
                bySubject.computeIfAbsent(u.getRemoteUserId(), s -> new java.util.ArrayList<>()).add(u);
            }
        }
        java.util.Comparator<graal.systems.core.User> oldest = java.util.Comparator.comparing(graal.systems.core.User::getCreated,
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(graal.systems.core.User::getId);
        return bySubject.entrySet().stream()
                .map(e -> {
                    graal.systems.core.User first = e.getValue().stream().min(oldest).orElseThrow();
                    boolean active = e.getValue().stream().noneMatch(graal.systems.core.User::isLocked);
                    return new Person(first.getId(), e.getKey(), first.getUsername(), active, first.getCreated());
                })
                .sorted(java.util.Comparator.comparing(Person::created, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                        .thenComparing(Person::userId))
                .toList();
    }

    /**
     * What a round changes for one KDC, decided from the rows alone: {@code locked} (an active principal whose
     * person is
     * deactivated or locked: revoked, an explicit event), {@code absent} (an active principal whose person is no
     * longer a
     * user of graal: revoked, under the guard of a mass removal), {@code restore} (a principal revoked by the
     * directory whose
     * person is active again), {@code create} (an active person without principal, when the KDC issues to users).
     */
    record Plan(List<ManagedKdcPrincipal> locked, List<ManagedKdcPrincipal> absent, List<ManagedKdcPrincipal> restore, List<Person> create) {
    }

    static Plan plan(boolean ssoUsers, List<Person> persons, List<ManagedKdcPrincipal> principals) {
        Map<String, ManagedKdcPrincipal> bySubject = new java.util.HashMap<>();
        for (ManagedKdcPrincipal p : principals) {
            if (ManagedKdcPrincipal.USER.equals(p.getKind()) && p.getUserSubject() != null) {
                bySubject.put(p.getUserSubject(), p);
            }
        }
        List<ManagedKdcPrincipal> locked = new java.util.ArrayList<>();
        List<ManagedKdcPrincipal> restore = new java.util.ArrayList<>();
        List<Person> create = new java.util.ArrayList<>();
        java.util.Set<String> subjects = new java.util.HashSet<>();
        for (Person person : persons) {
            subjects.add(person.subject());
            ManagedKdcPrincipal p = bySubject.get(person.subject());
            if (!person.active()) {
                if (p != null && !p.isRetired()) {
                    locked.add(p);
                }
            } else if (p != null) {
                if (p.isRetired() && ManagedKdcPrincipal.REVOKED_BY_DIRECTORY.equals(p.getRetiredReason())) {
                    restore.add(p);
                }
            } else if (ssoUsers) {
                create.add(person);
            }
        }
        List<ManagedKdcPrincipal> absent = bySubject.values().stream()
                .filter(p -> !p.isRetired() && !subjects.contains(p.getUserSubject()))
                .sorted(java.util.Comparator.comparing(ManagedKdcPrincipal::getName))
                .toList();
        return new Plan(locked, absent, restore, create);
    }

    /** What one round did to one KDC: counts for the log, and the persons it does not publish. */
    private static final class Round {
        int created;
        int revoked;
        int restored;
        /** The KDC was marked "list to push" by this round. */
        boolean marked;
        final List<graal.systems.system.ManagedKdcUserIssue> issues = new java.util.ArrayList<>();

        boolean changed() {
            return this.created + this.revoked + this.restored > 0;
        }
    }

    /**
     * Lot DK1 (ADR 0125), on the leader ({@code ManagedKdcUserReconciliation}, every minute by default): every managed KDC
     * follows the persons of its tenant. Its rows first, then at most ONE patch of its Deployment (a rolling update, the
     * KG1 rollout without outage), never one per person. A tenant in fault does not stop the others: each KDC is bounded by
     * {@code kdc-timeout}; a KDC deleted during its round is skipped without a word; a transient failure (the database or
     * the cluster busy) is said in INFO, a WARN only from {@value #WARN_AFTER_ROUNDS} consecutive rounds. The cluster is
     * never asked when nothing changed and nothing is left to push.
     */
    @Override
    public Mono<List<String>> syncDirectoryUsers() {
        if (this.users == null || this.tenants == null || this.scheduler.unavailable() != null) {
            return Mono.just(List.of());
        }
        return retireFormerKdcProxyIds().thenMany(this.repository.findAllKdcs())
                .concatMap(kdc -> syncKdc(kdc)
                        .timeout(this.userSyncKdcTimeout)
                        .doOnSuccess(done -> this.failedRounds.remove(kdc.getId()))
                        .onErrorResume(e -> roundFailed(kdc, e)))
                .collectList();
    }

    /**
     * Second review of DK1 (2026-12-07): the former {@code proxyId} of every KDC past its deadline is set to NULL (by the
     * clock of PostgreSQL; the relay already ignored it). Best effort: a failure is said and tried again next round.
     */
    private Mono<Void> retireFormerKdcProxyIds() {
        if (this.keepFormerKdcKeys) {
            return Mono.empty();
        }
        return this.repository.retireFormerKdcProxyIds()
                .doOnNext(count -> {
                    if (count > 0) {
                        log.info("KKDCP relay: old key removed from {} managed KDC(s), deadline passed", count);
                    }
                })
                .onErrorResume(e -> {
                    log.info("KKDCP relay: old KDC keys not removed this round ({})", e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
    }

    /**
     * Observed on DEV (2026-12-06, graal-api f08e349c): "users not synchronized this round
     * (DataAccessResourceFailureException)" at the round that followed each launch of a run with a {@code
     * kerberos_managed}
     * connection — PostgreSQL: {@code 55P03 canceling statement due to lock timeout} on {@code update kerberos_kdc
     * set
     * users_synced_at}, the row locked by the transaction of the launch ({@code touchKdc} of {@link #patch}, now
     * removed).
     * A KDC deleted meanwhile: skipped, nothing said above DEBUG.
     */
    private Mono<String> roundFailed(ManagedKdc kdc, Throwable e) {
        return this.repository.findKdc(kdc.getTenantId())
                .map(found -> kdc.getId().equals(found.getId()))
                .defaultIfEmpty(Boolean.FALSE)
                .onErrorReturn(Boolean.TRUE)
                .flatMap(still -> {
                    if (!still) {
                        this.failedRounds.remove(kdc.getId());
                        this.failedPatches.remove(kdc.getId());
                        log.debug("Managed KDC {}: deleted during the user round, skipped", kdc.getId());
                        return Mono.<String>empty();
                    }
                    int rounds = this.failedRounds.merge(kdc.getId(), 1, Integer::sum);
                    if (!transientFailure(e) || rounds >= WARN_AFTER_ROUNDS) {
                        log.warn("Managed KDC {}: users not synchronized ({} round(s) in a row, {})", kdc.getId(), rounds, e.getClass().getSimpleName());
                    } else {
                        log.info("Managed KDC {}: user round postponed, database or cluster busy ({}); resumed on the next round",
                                kdc.getId(), e.getClass().getSimpleName());
                    }
                    return Mono.<String>empty();
                });
    }

    /**
     * A failure that the next round will most likely not see: the round's own deadline, a lock or statement timeout, a
     * serialization failure, a busy pool or database, a refused connection (SQLSTATE 55P03, 57014, 40001, 40P01, 53300,
     * class 08), the 503 of a busy KDC lock.
     */
    static boolean transientFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.util.concurrent.TimeoutException || t instanceof ServiceUnavailableException
                    || t instanceof org.springframework.dao.TransientDataAccessException
                    || t instanceof org.springframework.dao.DataAccessResourceFailureException
                    || t instanceof org.springframework.dao.PessimisticLockingFailureException
                    || t instanceof io.r2dbc.spi.R2dbcTransientException) {
                return true;
            }
            if (t instanceof io.r2dbc.spi.R2dbcException r2dbc && r2dbc.getSqlState() != null) {
                String state = r2dbc.getSqlState();
                if (List.of("55P03", "57014", "40001", "40P01", "53300").contains(state) || state.startsWith("08")) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private Mono<String> syncKdc(ManagedKdc kdc) {
        return this.tenants.findTenantById(kdc.getTenantId())
                .onErrorResume(graal.systems.core.InternalException.class, e -> Mono.empty())
                .filter(tenant -> kdc.getTenantId().equals(tenant.getId()) && tenant.getRealm() != null
                        && !graal.systems.core.SharedConstants.ADMIN_REALM.equals(tenant.getRealm()))
                .flatMap(tenant -> Mono.zip(this.users.findUsers(tenant).collectList(),
                                this.repository.findPrincipalsIncludingRetired(tenant.getId(), kdc.getId()).collectList(),
                                this.repository.findUserIssues(tenant.getId(), kdc.getId()).collectList())
                        .flatMap(t -> apply(tenant, kdc, persons(t.getT1()), t.getT2(), t.getT3())));
    }

    private Mono<String> apply(Tenant tenant, ManagedKdc kdc, List<Person> persons, List<ManagedKdcPrincipal> principals,
                               List<graal.systems.system.ManagedKdcUserIssue> previous) {
        Plan plan = plan(kdc.isSsoUsers(), persons, principals);
        Round round = new Round();
        long activeUsers = principals.stream().filter(p -> ManagedKdcPrincipal.USER.equals(p.getKind()) && !p.isRetired()).count();
        List<ManagedKdcPrincipal> absent = plan.absent();
        if (absent.size() > maxRevocationsPerRound((int) activeUsers)) {
            // The KG2c guard: an emptied directory (recreated realm, outage) does not remove everyone. A deactivation, for
            // its
            // part, is an explicit event (lock of the record) and passes.
            log.warn("Managed KDC {}: {} user principals out of {} with no person in graal, above the cap of one round ({}): "
                    + "no removal, to be checked by an administrator", kdc.getId(), absent.size(), activeUsers, maxRevocationsPerRound((int) activeUsers));
            absent = List.of();
        }
        java.time.Instant now = this.instantFactory.now();
        Map<String, graal.systems.system.ManagedKdcUserIssue> before = new java.util.HashMap<>();
        previous.forEach(i -> before.put(i.getUserSubject(), i));
        Mono<Void> revocations = Flux.concat(Flux.fromIterable(plan.locked()), Flux.fromIterable(absent))
                .concatMap(p -> this.repository.revokeUserPrincipal(tenant.getId(), kdc.getId(), p.getId(), ManagedKdcPrincipal.REVOKED_BY_DIRECTORY)
                        .filter(Boolean::booleanValue)
                        .doOnNext(r -> {
                            round.revoked++;
                            log.info("Managed KDC {}: user principal {} revoked, its user is disabled, locked or removed",
                                    kdc.getId(), p.getId());
                        }))
                .then();
        Mono<Void> restorations = Flux.fromIterable(plan.restore())
                .concatMap(p -> this.repository.restoreUserPrincipal(tenant.getId(), kdc.getId(), p.getId(), MAX_USERS)
                        .doOnNext(r -> {
                            round.restored++;
                            log.info("Managed KDC {}: user principal {} restored, its user is active again", kdc.getId(), p.getId());
                        })
                        .onErrorResume(ManagedKdcRepositoryAdapter.UserLimitReached.class, e -> {
                            persons.stream().filter(person -> person.subject().equals(p.getUserSubject())).findFirst()
                                    .ifPresent(person -> round.issues.add(issue(person, p.getName(), graal.systems.system.ManagedKdcUserIssue.LIMIT, now)));
                            return Mono.empty();
                        }))
                .then();
        Mono<Void> creations = Mono.defer(() -> createAll(tenant, kdc, plan.create(), activeUsers - round.revoked + round.restored, before, round, now));
        return revocations.then(restorations)
                // The rows changed: the KDC is "to push" BEFORE its patch — a leader that stops here, or a patch that
                // fails, leaves it marked, and the next round (any leader) pushes it.
                .then(Mono.defer(() -> markIfChanged(tenant, kdc, round)))
                .then(creations)
                .then(Mono.defer(() -> markIfChanged(tenant, kdc, round)))
                .then(Mono.defer(() -> push(tenant, kdc, round)))
                .then(Mono.defer(() -> recordIssues(tenant, kdc, previous, round.issues, now)))
                .then(Mono.fromSupplier(() -> tenant.getId() + ": +" + round.created + " -" + round.revoked + " ~" + round.restored
                        + " !" + round.issues.size()));
    }

    private Mono<Void> markIfChanged(Tenant tenant, ManagedKdc kdc, Round round) {
        if (round.marked || !round.changed() || !kdc.isSsoUsers()) {
            return Mono.empty();
        }
        round.marked = true;
        return this.repository.markPrincipalsPending(tenant.getId(), kdc.getId());
    }

    /**
     * The creations of a round. Review of DK1: a person already named {@code limit} is NOT tried again while the KDC
     * still
     * serves {@value #MAX_USERS} users (no Keycloak call, no lock: its issue is kept as it was); once the count has
     * gone
     * down, it is tried like the others — the cap is counted under the lock of the KDC anyway. The Keycloak accounts
     * are
     * read once for the persons tried; Keycloak silent: no creation this round, their former issues kept.
     */
    private Mono<Void> createAll(Tenant tenant, ManagedKdc kdc, List<Person> create, long served,
                                 Map<String, graal.systems.system.ManagedKdcUserIssue> before, Round round, java.time.Instant now) {
        List<Person> candidates = create.stream().filter(p -> !this.notPersons.contains(p.subject())).toList();
        if (candidates.isEmpty()) {
            return Mono.empty();
        }
        boolean full = served >= MAX_USERS;
        List<Person> tried = new java.util.ArrayList<>();
        for (Person person : candidates) {
            graal.systems.system.ManagedKdcUserIssue former = before.get(person.subject());
            if (full && former != null && graal.systems.system.ManagedKdcUserIssue.LIMIT.equals(former.getReason())) {
                round.issues.add(issue(person, former.getName(), graal.systems.system.ManagedKdcUserIssue.LIMIT, now));
            } else {
                tried.add(person);
            }
        }
        if (tried.isEmpty()) {
            return Mono.empty();
        }
        if (this.directory == null) {
            log.debug("Managed KDC {}: no Keycloak directory, no creation in advance", kdc.getId());
            return Mono.empty();
        }
        return this.directory.accounts(tenant, tried.stream().map(Person::subject).toList())
                .map(java.util.Optional::of)
                .onErrorResume(e -> {
                    log.info("Managed KDC {}: unreadable Keycloak accounts ({}): no creation in advance this round", kdc.getId(), e.getClass().getSimpleName());
                    tried.forEach(person -> java.util.Optional.ofNullable(before.get(person.subject())).ifPresent(round.issues::add));
                    return Mono.just(java.util.Optional.empty());
                })
                .flatMap(accounts -> accounts.isEmpty() ? Mono.<Void>empty() : Flux.fromIterable(tried)
                        .concatMap(person -> createInAdvance(tenant, kdc, person, accounts.get().get(person.subject()), now).doOnNext(issue -> {
                            if (issue.getReason() == null) {
                                round.created++;
                            } else {
                                round.issues.add(issue);
                            }
                        }))
                        .then());
    }

    private static graal.systems.system.ManagedKdcUserIssue issue(Person person, String name, String reason, java.time.Instant now) {
        return new graal.systems.system.ManagedKdcUserIssue(person.userId(), person.subject(), name, reason, now);
    }

    /**
     * The principal of an active person, created in advance under the KG2b rules: the name frozen to its {@code sub}
     * in the
     * tenant, else the normalised user name of its KEYCLOAK account ({@link KerberosUserSso#normalise}; review of
     * DK1: never
     * the user name of graal's record, which a PATCH may change), bound to it now; the first arrived keeps a name; a
     * name
     * that is the first component of a run or service principal is taken; the cap counted under the lock of the KDC.
     * Emits
     * an issue with a null reason when created, a named one otherwise; empty when there is nothing to create (an
     * account
     * unknown to the realm, disabled, or the broker of a platform administrator) or when a concurrent path (its
     * {@code graal kinit}) created it meanwhile.
     */
    private Mono<graal.systems.system.ManagedKdcUserIssue> createInAdvance(Tenant tenant, ManagedKdc kdc, Person person,
                                                                          KerberosUserDirectoryAdapter.Account account, java.time.Instant now) {
        if (account == null || !account.enabled()) {
            return Mono.empty();
        }
        if (account.platformAdministrator()) {
            this.notPersons.add(person.subject());
            log.info("Managed KDC {}: record {} is the account of a platform administrator (broker admin): never a principal",
                    kdc.getId(), person.userId());
            return Mono.empty();
        }
        return this.repository.findUserNameBySubject(tenant.getId(), person.subject())
                .map(java.util.Optional::of)
                .switchIfEmpty(Mono.fromSupplier(() -> KerberosUserSso.normalise(account.username())))
                .flatMap(candidate -> {
                    if (candidate.isEmpty()) {
                        return Mono.just(issue(person, null, graal.systems.system.ManagedKdcUserIssue.NAME_INVALID, now));
                    }
                    String name = candidate.get();
                    Mono<graal.systems.system.ManagedKdcUserIssue> taken = Mono.fromSupplier(() -> issue(person, name,
                            graal.systems.system.ManagedKdcUserIssue.NAME_TAKEN, now));
                    return this.repository.findPrincipalByName(tenant.getId(), kdc.getId(), name)
                            .flatMap(other -> taken)
                            .switchIfEmpty(Mono.defer(() -> this.repository.nameShadowsAServicePrincipal(tenant.getId(), kdc.getId(), name)
                                    .flatMap(shadow -> shadow ? taken : Mono.<graal.systems.system.ManagedKdcUserIssue>empty())))
                            .switchIfEmpty(Mono.defer(() -> this.repository.bindUserName(tenant.getId(), name, person.subject(), now)
                                    .map(person.subject()::equals)
                                    .defaultIfEmpty(Boolean.FALSE)
                                    .flatMap(mine -> {
                                        if (!mine) {
                                            return taken;
                                        }
                                        ManagedKdcPrincipal created = principal(kdc, name, ManagedKdcPrincipal.USER, null);
                                        created.setUserSubject(person.subject());
                                        return this.repository.createUserPrincipal(created, MAX_USERS)
                                                .map(p -> issue(person, name, null, now))
                                                .onErrorResume(ManagedKdcRepositoryAdapter.UserLimitReached.class,
                                                        e -> Mono.just(issue(person, name, graal.systems.system.ManagedKdcUserIssue.LIMIT, now)))
                                                // A concurrent creation: by the same sub (its graal kinit) — nothing to do — or of the name.
                                                .switchIfEmpty(Mono.defer(() -> this.repository.findUserPrincipalBySubject(tenant.getId(), kdc.getId(), person.subject())
                                                        .hasElement()
                                                        .flatMap(mineAlready -> mineAlready ? Mono.<graal.systems.system.ManagedKdcUserIssue>empty() : taken)));
                                    })));
                });
    }

    /**
     * ONE patch of the KDC's Deployment for the whole round, as its system: when this round changed the user
     * principals of
     * a KDC that issues to users, or when the KDC is still "to push" (a former patch refused, by any path, on any
     * leader —
     * review of DK1: the mark is in the row, no longer in the memory of the leader). Success: the mark is cleared up
     * to the
     * instant taken BEFORE the patch read the list (a mark set later, by a change this patch may not carry, stays).
     * Second
     * review of DK1 (2026-12-07): that instant and every mark are read from the clock of PostgreSQL, never from the
     * clocks of
     * the replicas — a replica behind by a few seconds no longer clears a mark set after its patch read the list.
     * Refused:
     * the mark stays; INFO, then WARN from {@value #WARN_AFTER_ROUNDS} refused patches in a row.
     */
    private Mono<Void> push(Tenant tenant, ManagedKdc kdc, Round round) {
        boolean pending = kdc.getPrincipalsPendingSince() != null;
        if (!round.marked && !pending) {
            return Mono.empty();
        }
        return this.repository.databaseNow().flatMap(upTo -> asSystem(tenant, patch(tenant, kdc))
                .flatMap(list -> this.repository.clearPrincipalsPending(tenant.getId(), kdc.getId(), upTo).thenReturn(list)))
                .doOnNext(list -> {
                    this.failedPatches.remove(kdc.getId());
                    log.info("Managed KDC {}: principal list patched once for this round ({} created, {} revoked, {} restored{})",
                            kdc.getId(), round.created, round.revoked, round.restored, pending ? ", pending list postponed" : "");
                })
                .onErrorResume(e -> {
                    int refused = this.failedPatches.merge(kdc.getId(), 1, Integer::sum);
                    if (refused >= WARN_AFTER_ROUNDS) {
                        log.warn("Managed KDC {}: the principal list no longer reaches the KDC ({} patches refused in a row, {}, list pending since {}): "
                                + "a revoked principal may still be served there", kdc.getId(), refused, e.getClass().getSimpleName(),
                                kdc.getPrincipalsPendingSince() == null ? "ce tour" : kdc.getPrincipalsPendingSince());
                    } else {
                        log.info("Managed KDC {}: round patch refused ({}), postponed to the next round", kdc.getId(), e.getClass().getSimpleName());
                    }
                    return Mono.empty();
                })
                .then();
    }

    /**
     * The persons this KDC does not publish, replaced (as a diff, by the repository). Its {@code since} is kept from
     * round to
     * round while the reason stays the same. The NEW ones are summed up in ONE line per KDC, by reason with their
     * count
     * (review of DK1: never a name, never a line per person).
     */
    private Mono<Void> recordIssues(Tenant tenant, ManagedKdc kdc, List<graal.systems.system.ManagedKdcUserIssue> previous,
                                    List<graal.systems.system.ManagedKdcUserIssue> issues, java.time.Instant now) {
        Map<String, graal.systems.system.ManagedKdcUserIssue> before = new java.util.HashMap<>();
        previous.forEach(i -> before.put(i.getUserSubject(), i));
        Map<String, Integer> fresh = new java.util.TreeMap<>();
        for (graal.systems.system.ManagedKdcUserIssue issue : issues) {
            graal.systems.system.ManagedKdcUserIssue former = before.get(issue.getUserSubject());
            if (former != null && Objects.equals(former.getReason(), issue.getReason()) && former.getSince() != null) {
                issue.setSince(former.getSince());
            } else {
                fresh.merge(issue.getReason(), 1, Integer::sum);
            }
        }
        if (!fresh.isEmpty()) {
            log.warn("Managed KDC {}: people without a principal created in advance, new this round: {}; details from the administrator "
                    + "(GET /kerberos/kdc, user_sync.issues), their graal kinit will tell", kdc.getId(),
                    fresh.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(java.util.stream.Collectors.joining(", ")));
        }
        return this.repository.replaceUserIssues(tenant.getId(), kdc.getId(), issues, now);
    }

    // --- the daily reconciliation of the users (lot KG2c) --------------------------------------------------------------

    /**
     * Every user principal whose {@code sub} Keycloak no longer knows is REVOKED (as by the administrator's DELETE:
     * out of
     * the KDC, its name kept), then its KDC patched as the system of the tenant. Idempotent (a revoked principal is
     * not
     * asked again — except one revoked by the DIRECTORY, whose reason becomes {@code deleted}: review of DK1, its
     * reactivation in graal never puts it back). A tenant whose directory does not answer, or whose realm is not
     * found, is
     * skipped whole — never "every user is gone". Returns what was revoked ({@code tenant: id}).
     */
    @Override
    public Mono<List<String>> reconcileDeletedUsers() {
        if (this.directory == null || this.tenants == null) {
            return Mono.just(List.of());
        }
        return this.repository.findAllKdcs()
                .concatMap(kdc -> reconcile(kdc).onErrorResume(e -> {
                    log.warn("Managed KDC {}: users not reconciled this round ({})", kdc.getId(), e.getClass().getSimpleName());
                    return Mono.just(List.of());
                }))
                .flatMapIterable(revoked -> revoked)
                .collectList()
                .doOnNext(revoked -> revoked.forEach(r -> log.info("Managed KDC: user principal revoked, its user no longer exists in Keycloak: {}", r)));
    }

    /** At most this many revocations per KDC and per round: 5, or a fifth of its users if more. */
    static int maxRevocationsPerRound(int users) {
        return Math.max(5, users / 5);
    }

    private Mono<List<String>> reconcile(ManagedKdc kdc) {
        return this.repository.findPrincipalsIncludingRetired(kdc.getTenantId(), kdc.getId())
                .filter(p -> ManagedKdcPrincipal.USER.equals(p.getKind()) && p.getUserSubject() != null
                        && (!p.isRetired() || ManagedKdcPrincipal.REVOKED_BY_DIRECTORY.equals(p.getRetiredReason())))
                .collectList()
                .filter(users -> !users.isEmpty())
                .flatMap(users -> this.tenants.findTenantById(kdc.getTenantId())
                        .flatMap(tenant -> this.directory.missingUsers(tenant, users.stream().map(ManagedKdcPrincipal::getUserSubject).toList())
                                .flatMap(missing -> {
                                    List<ManagedKdcPrincipal> gone = users.stream().filter(p -> missing.contains(p.getUserSubject())).toList();
                                    if (gone.isEmpty()) {
                                        return Mono.just(List.<String>of());
                                    }
                                    if (gone.size() > maxRevocationsPerRound(users.size())) {
                                        // Review KG2c no. 4: a realm recreated under the same name, an LDAP directory answering 404 during an outage…
                                        // would give 100% absent. Nothing is revoked; an administrator decides.
                                        log.warn("Managed KDC {}: {} users out of {} missing from Keycloak, above the cap of one round ({}): "
                                                + "no revocation, to be checked by an administrator", kdc.getId(), gone.size(), users.size(),
                                                maxRevocationsPerRound(users.size()));
                                        return Mono.just(List.<String>of());
                                    }
                                    boolean served = gone.stream().anyMatch(p -> !p.isRetired());
                                    // Lot DK1 : reason `deleted` — the account is gone, the synchronisation never puts it back.
                                    return Flux.fromIterable(gone)
                                            .concatMap(p -> this.repository.revokeUserPrincipal(kdc.getTenantId(), kdc.getId(), p.getId(),
                                                            ManagedKdcPrincipal.REVOKED_DELETED)
                                                    .thenReturn(tenant.getId() + ": " + p.getId()))
                                            .collectList()
                                            // Only a principal the KDC still served needs a patch.
                                            .flatMap(revoked -> served ? asSystem(tenant, patch(tenant, kdc)).thenReturn(revoked) : Mono.just(revoked));
                                })))
                .defaultIfEmpty(List.of());
    }
}
