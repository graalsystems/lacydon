package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KerberosClusterSecrets;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosRealm;
import graal.systems.system.KerberosTrusts;
import graal.systems.system.KeytabFile;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.ManagedKdc;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.KerberosIdentityRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.port.KerberosIdentityManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The DECLARED Kerberos realms of a tenant and the Kerberos identities of a project (ADR 0114, lot K2, resources
 * PR).
 *
 * <h2>Realms</h2>
 * <p>Key (tenant, name). Name in uppercase DNS labels ({@link KerberosTrusts#PARTNER}), never {@code GRAAL} or
 * {@code *.GRAAL}, never that of the tenant's managed KDC (409, and {@code POST /kerberos/kdc} in turn refuses
 * the name
 * of a declared realm: {@code ManagedKdcManager}). KDC: 1 to 5 {@code host[:port]}, reached over TCP by the
 * runs, never
 * loopback, a link-local, the unspecified address, a multicast or a cluster name ({@code *.svc},
 * {@code *.cluster.local}, {@code localhost}). AES only; RC4 and DES: 400. Durations: at least 300 s. The realm
 * of the
 * managed KDC is not a row: a read-only PROJECTION ({@code managed: true}, id of the KDC).</p>
 *
 * <h2>Identities</h2>
 * <p>Sources {@code keytab} and {@code password}: a platform secret bound to the PROJECT, marked
 * {@value LowCodeCredentials#SECRET_KEYTAB_LABEL} or {@value LowCodeCredentials#SECRET_PASSWORD_LABEL} and
 * {@value LowCodeCredentials#SECRET_REALM_LABEL}{@code =<REALM>}, that the caller reads ({@code /secret/read}).
 * A keytab
 * is READ on write ({@link KeytabFile}): without a key for the principal, or RC4/DES only, 400; kvno and types
 * observed.
 * The keytab is NEVER logged or returned. {@code cluster-secret} (lot K3): a Secret in the namespace of an
 * infrastructure, NEVER read ({@code /infrastructure/edit}, place of {@link KerberosClusterSecrets}). {@code
 * managed}: the
 * principal {@code run/<project>@<realm of the managed KDC>}, set on read.</p>
 *
 * <p>Permissions (plan K2/K3, §2): see {@link KerberosIdentityManagerInputPort}. The permission is checked
 * BEFORE the
 * body is read. A connection that designates an identity ({@code kerberos_identity_id}) makes it undeletable
 * (409), an
 * identity makes its realm undeletable (409); the foreign keys ({@code ON DELETE RESTRICT}) are the safety
 * net.</p>
 */
@Slf4j
@Service
public class KerberosIdentityManager implements KerberosIdentityManagerInputPort {

    static final Set<String> REALM_FIELDS = Set.of("name", "kdcs", "enctypes", "domain_realm", "capaths", "ticket_lifetime",
            "renew_lifetime", "description");
    static final Set<String> REALM_READ_ONLY = Set.of("id", "managed", "owner", "created", "updated");
    static final Set<String> IDENTITY_FIELDS = Set.of("name", "principal", "realm_id", "source", "secret_id", "infrastructure_id",
            "secret_name", "secret_key", "content", "kvno", "expires_at");
    static final Set<String> IDENTITY_READ_ONLY = Set.of("id", "project_id", "enctypes_observed", "kvno_observed_at", "owner",
            "created", "updated");
    static final int MAX_DOMAIN_REALM = 64;
    static final int MAX_CAPATHS = 16;
    static final int MAX_LIFETIME = 30 * 24 * 3600;
    static final int MAX_DESCRIPTION = 1024;
    static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$");
    static final List<String> CLUSTER_SUFFIXES = List.of(".svc", ".cluster.local", ".localhost", ".local");

    private final KerberosIdentityRepositoryAdapter repository;
    private final ManagedKdcRepositoryAdapter kdcs;
    private final ProjectRepositoryAdapter projects;
    private final SecretManagerInputPort secrets;
    private final RbacService rbac;
    private final InstantFactory instantFactory;
    private final ObjectProvider<ManagedKdcSchedulerAdapter> kdcScheduler;

    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    /** ADR 0114, lot K3: the infrastructures (place of a {@code cluster-secret} identity); absent from hand-built tests. */
    private graal.systems.system.adapter.InfrastructureRepositoryAdapter infrastructures;
    private graal.systems.k8s.NamespaceUtils namespaces;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setInfrastructures(graal.systems.system.adapter.InfrastructureRepositoryAdapter infrastructures) {
        this.infrastructures = infrastructures;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setNamespaces(graal.systems.k8s.NamespaceUtils namespaces) {
        this.namespaces = namespaces;
    }

    public KerberosIdentityManager(KerberosIdentityRepositoryAdapter repository, ManagedKdcRepositoryAdapter kdcs,
                                   ProjectRepositoryAdapter projects, SecretManagerInputPort secrets, RbacService rbac,
                                   InstantFactory instantFactory, ObjectProvider<ManagedKdcSchedulerAdapter> kdcScheduler) {
        this.repository = repository;
        this.kdcs = kdcs;
        this.projects = projects;
        this.secrets = secrets;
        this.rbac = rbac;
        this.instantFactory = instantFactory;
        this.kdcScheduler = kdcScheduler;
    }

    // --- rights --------------------------------------------------------------------------------------------------------

    private static Scope tenantAdmin(Tenant tenant) {
        return Scope.of(CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN);
    }

    private static Scope read(Project project) {
        return Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_READ);
    }

    private static Scope edit(Project project) {
        return Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT);
    }

    /**
     * {@code action} if the caller administers the tenant or edits at least one of its projects (the pattern of
     * {@code DirectoryReaders}); otherwise the usual refusal of the RBAC on {@code /tenant/admin} (403, in the audit).
     */
    private <T> Mono<T> asRealmReader(Tenant tenant, Mono<T> action) {
        return this.rbac.hasPermission(tenant, tenantAdmin(tenant))
                .flatMap(admin -> admin ? Mono.just(true) : editsAProject(tenant))
                .flatMap(allowed -> allowed ? action : this.rbac.doIfPermission(tenant, tenantAdmin(tenant), action));
    }

    Mono<Boolean> editsAProject(Tenant tenant) {
        return this.projects.findProjectsWithUserScope(tenant)
                .concatMap(p -> this.rbac.hasPermission(tenant, edit(p)))
                .any(Boolean::booleanValue);
    }

    private <T> Mono<T> asTenantAdmin(Tenant tenant, Mono<T> action) {
        return this.rbac.doIfPermission(tenant, tenantAdmin(tenant), action);
    }

    // --- realms --------------------------------------------------------------------------------------------------------

    @Override
    public Flux<KerberosRealm> findRealms(Tenant tenant) {
        return asRealmReader(tenant, Mono.defer(() -> this.repository.findRealms(tenant.getId()).collectList()
                        .flatMap(declared -> managedRealm(tenant).map(managed -> {
                            List<KerberosRealm> all = new ArrayList<>(declared);
                            managed.ifPresent(all::add);
                            return all;
                        }))))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<KerberosRealm> findRealm(Tenant tenant, String realmId) {
        return asRealmReader(tenant, Mono.defer(() -> this.repository.findRealm(tenant.getId(), realmId)
                .switchIfEmpty(Mono.defer(() -> managedRealm(tenant).flatMap(m -> Mono.justOrEmpty(m.filter(r -> r.getId().equals(realmId))))))));
    }

    @Override
    public Mono<KerberosRealm> createRealm(Tenant tenant, Mono<Map<String, Object>> body) {
        return asTenantAdmin(tenant, Mono.defer(() -> body
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                // Dev proof of K2 (#949): the name of the MANAGED KDC (often `<TENANT>.GRAAL`) is first a conflict — 409
                // KERBEROS_REALM_ALREADY_EXISTS, as the contract announces and as POST /kerberos/kdc does the other way round —
                // before the reserved names rule (400), which made it unreachable for a managed realm in *.GRAAL.
                .flatMap(request -> refuseManagedRealmName(tenant, request.get("name")).thenReturn(request))
                .flatMap(request -> {
                    KerberosRealm realm = new KerberosRealm();
                    realm.setName(realmName(request.get("name")));
                    applyRealm(realm, request);
                    Instant now = this.instantFactory.now();
                    realm.setId(UUID.randomUUID().toString());
                    realm.setTenantId(tenant.getId());
                    realm.setCreated(now);
                    realm.setUpdated(now);
                    return currentUser().defaultIfEmpty("").flatMap(user -> {
                        realm.setOwner(user.isEmpty() ? null : user);
                        return refuseTakenRealmName(tenant, realm.getName())
                                .then(Mono.defer(() -> this.repository.createRealm(realm)))
                                .onErrorMap(e -> isUniqueViolation(e) || e instanceof KerberosIdentityRepositoryAdapter.RealmNameTaken,
                                        e -> StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(realm.getName()));
                    });
                })));
    }

    /** 409 when {@code name} (as sent, stripped) is the realm of the managed KDC of the tenant; empty otherwise. */
    private Mono<Void> refuseManagedRealmName(Tenant tenant, Object name) {
        if (!(name instanceof String raw) || raw.isBlank()) {
            return Mono.empty();
        }
        String asked = raw.strip();
        return this.kdcs.findKdc(tenant.getId())
                .filter(kdc -> asked.equals(kdc.getRealm()))
                .flatMap(kdc -> Mono.<Void>error(StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(asked)));
    }

    /** 409 when the tenant declares a realm of that name, or when it is the realm of its managed KDC. */
    private Mono<Void> refuseTakenRealmName(Tenant tenant, String name) {
        return this.repository.findRealmByName(tenant.getId(), name)
                .flatMap(present -> Mono.<Void>error(StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(name)))
                .then(this.kdcs.findKdc(tenant.getId())
                        .filter(kdc -> name.equals(kdc.getRealm()))
                        .flatMap(kdc -> Mono.<Void>error(StandardErrorCodes.KERBEROS_REALM_ALREADY_EXISTS.conflict(name))));
    }

    @Override
    public Mono<KerberosRealm> updateRealm(Tenant tenant, String realmId, Function<KerberosRealm, Mono<Map<String, Object>>> patch) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findRealm(tenant.getId(), realmId)
                .switchIfEmpty(Mono.defer(() -> refuseManaged(tenant, realmId)))
                .flatMap(old -> patch.apply(copy(old))
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .flatMap(request -> {
                            if (!Objects.equals(request.get("name"), old.getName())) {
                                return Mono.error(realmInvalid("name never changes: declare another realm"));
                            }
                            KerberosRealm realm = copy(old);
                            realm.setKdcs(null);
                            realm.setEnctypes(null);
                            realm.setDomainRealm(null);
                            realm.setCapaths(null);
                            realm.setTicketLifetime(null);
                            realm.setRenewLifetime(null);
                            realm.setDescription(null);
                            applyRealm(realm, request);
                            realm.setUpdated(this.instantFactory.now());
                            return readsTheKeysIfKdcsMove(tenant, old, realm).then(Mono.defer(() -> this.repository.updateRealm(realm)));
                        }))));
    }

    /**
     * Security review of K2/K4 (2026-11-25, minor 5): moving the KDCs of a realm means choosing to whom the runs of
     * its
     * identities present their PA-ENC-TIMESTAMP — encrypted with the principal's key, crackable offline when it
     * comes
     * from a password. {@code /tenant/admin} is therefore not enough: whoever changes the SET of {@code kdcs} must
     * also
     * READ ({@code /secret/read}) the secret of every {@code keytab} or {@code password} identity of the realm, all
     * projects together — otherwise the ordinary RBAC refusal (403, in the audit log), nothing is written. A changed
     * order
     * or the other fields: nothing more. The catalog's Tenant Administrator ({@code /*}) reads all the tenant's
     * secrets:
     * the check only bites on a custom role that carries {@code /tenant/admin} without {@code /secret/read}.
     */
    private Mono<Void> readsTheKeysIfKdcsMove(Tenant tenant, KerberosRealm old, KerberosRealm realm) {
        Set<String> before = old.getKdcs() == null ? Set.of() : Set.copyOf(old.getKdcs());
        Set<String> after = realm.getKdcs() == null ? Set.of() : Set.copyOf(realm.getKdcs());
        if (before.equals(after)) {
            return Mono.empty();
        }
        return this.repository.findIdentitiesOfRealm(tenant.getId(), old.getId())
                .filter(i -> (KerberosIdentity.KEYTAB.equals(i.getSource()) || KerberosIdentity.PASSWORD.equals(i.getSource()))
                        && i.getSecretId() != null && !i.getSecretId().isBlank())
                .map(KerberosIdentity::getSecretId)
                .distinct()
                .concatMap(secretId -> this.rbac.doIfPermission(tenant, Scope.of(CommonActions.SECRET, secretId, CommonActions.SECRET_READ),
                        Mono.just(secretId)))
                .then();
    }

    /** The realm of the managed KDC: 400 (changed by /kerberos/kdc only); otherwise empty (404). */
    private Mono<KerberosRealm> refuseManaged(Tenant tenant, String realmId) {
        return this.kdcs.findKdc(tenant.getId())
                .filter(kdc -> kdc.getId().equals(realmId))
                .flatMap(kdc -> Mono.error(realmInvalid("the realm of the managed KDC is changed by /kerberos/kdc only, and goes with it")));
    }

    @Override
    public Mono<Boolean> deleteRealm(Tenant tenant, String realmId) {
        return asTenantAdmin(tenant, Mono.defer(() -> this.repository.findRealm(tenant.getId(), realmId)
                .switchIfEmpty(Mono.defer(() -> refuseManaged(tenant, realmId)))
                .flatMap(realm -> this.repository.countIdentitiesOfRealm(tenant.getId(), realm.getId())
                        .flatMap(used -> used > 0
                                ? Mono.<Boolean>error(StandardErrorCodes.KERBEROS_REALM_IN_USE.conflict(realm.getName(), used))
                                : this.repository.deleteRealm(tenant.getId(), realm.getId())
                                .onErrorMap(KerberosIdentityManager::isForeignKeyViolation,
                                        e -> StandardErrorCodes.KERBEROS_REALM_IN_USE.conflict(realm.getName(), "an")))
                        .filter(Boolean::booleanValue))));
    }

    /** The projection of the managed KDC of the tenant, if it has one: its realm, read only, under the id of the KDC. */
    Mono<Optional<KerberosRealm>> managedRealm(Tenant tenant) {
        return this.kdcs.findKdc(tenant.getId())
                .flatMap(kdc -> locate(tenant, kdc).defaultIfEmpty(kdc))
                .map(kdc -> Optional.of(projection(kdc)))
                .defaultIfEmpty(Optional.empty());
    }

    /** The host of the KDC from its infrastructure (no call to the cluster), read as the SYSTEM: a project editor reads it. */
    private Mono<ManagedKdc> locate(Tenant tenant, ManagedKdc kdc) {
        ManagedKdcSchedulerAdapter scheduler = this.kdcScheduler == null ? null : this.kdcScheduler.getIfAvailable();
        if (scheduler == null) {
            return Mono.empty();
        }
        return SystemAuthentications.runAsSystem(scheduler.locate(tenant, kdc), tenant.getId(), this.issuerOrigin)
                .onErrorResume(e -> {
                    log.warn("Managed KDC {}: unreadable address for the projection of its realm ({})", kdc.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    static KerberosRealm projection(ManagedKdc kdc) {
        KerberosRealm realm = new KerberosRealm();
        realm.setId(kdc.getId());
        realm.setTenantId(kdc.getTenantId());
        realm.setName(kdc.getRealm());
        realm.setKdcs(kdc.kdcAddress() == null ? null : List.of(kdc.kdcAddress()));
        realm.setEnctypes(KerberosTrusts.ENCTYPES);
        realm.setCreated(kdc.getCreated());
        realm.setUpdated(kdc.getUpdated());
        realm.setManaged(true);
        return realm;
    }

    // --- realm rules (pure) --------------------------------------------------------------------------------------------

    private static graal.systems.core.InternalException realmInvalid(String reason) {
        return StandardErrorCodes.KERBEROS_REALM_INVALID.wrapAsException(reason);
    }

    private static graal.systems.core.InternalException identityInvalid(String reason) {
        return StandardErrorCodes.KERBEROS_IDENTITY_INVALID.wrapAsException(reason);
    }

    static String realmName(Object value) {
        if (!(value instanceof String raw) || raw.isBlank()) {
            throw realmInvalid("name is required: the realm in upper case (e.g. AD.ACME.FR)");
        }
        String name = raw.strip();
        if (!KerberosTrusts.PARTNER.matcher(name).matches()) {
            throw realmInvalid("name must be DNS labels in UPPER case, 63 characters at most (an Active Directory realm is its DNS domain in upper case)");
        }
        if (name.equals(KerberosTrusts.MANAGED_SUFFIX) || name.endsWith("." + KerberosTrusts.MANAGED_SUFFIX)) {
            throw realmInvalid("name is a realm of graal (GRAAL, *.GRAAL): the managed KDC is declared by POST /kerberos/kdc");
        }
        return name;
    }

    /** Reads every writable field of {@code request} into {@code realm} (the name excepted); 400 named otherwise. */
    static void applyRealm(KerberosRealm realm, Map<String, Object> request) {
        for (String key : request.keySet()) {
            if (!REALM_FIELDS.contains(key) && !REALM_READ_ONLY.contains(key)) {
                throw realmInvalid("unknown field " + cut(key));
            }
        }
        realm.setKdcs(kdcs(request.get("kdcs")));
        realm.setEnctypes(enctypes(request.get("enctypes")));
        realm.setDomainRealm(domainRealm(request.get("domain_realm")));
        realm.setCapaths(capaths(request.get("capaths"), realm.getName()));
        Integer ticket = lifetime("ticket_lifetime", request.get("ticket_lifetime"));
        Integer renew = lifetime("renew_lifetime", request.get("renew_lifetime"));
        if (ticket != null && renew != null && renew < ticket) {
            throw realmInvalid("renew_lifetime must be at least ticket_lifetime");
        }
        realm.setTicketLifetime(ticket);
        realm.setRenewLifetime(renew);
        Object description = request.get("description");
        if (description != null && !(description instanceof String)) {
            throw realmInvalid("description must be a string");
        }
        String text = description == null || ((String) description).isBlank() ? null : (String) description;
        if (text != null && text.length() > MAX_DESCRIPTION) {
            throw realmInvalid("description takes " + MAX_DESCRIPTION + " characters at most");
        }
        realm.setDescription(text);
    }

    private static List<String> strings(String field, Object value) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw realmInvalid(field + " must be an array of strings");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw realmInvalid(field + " must be an array of non-empty strings");
            }
            out.add(s.strip());
        }
        return out;
    }

    static List<String> kdcs(Object value) {
        List<String> raw = strings("kdcs", value);
        if (raw.isEmpty()) {
            throw realmInvalid("kdcs is required: 1 to " + KerberosRealm.MAX_KDCS + " host[:port] of the KDCs of the realm");
        }
        if (raw.size() > KerberosRealm.MAX_KDCS) {
            throw realmInvalid("kdcs takes " + KerberosRealm.MAX_KDCS + " entries at most");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String entry : raw) {
            out.add(kdc(entry));
        }
        return List.copyOf(out);
    }

    /**
     * {@code host[:port]} in lower case: a DNS name or an IPv4 address, a port from 1 to 65535. A destination of the runs
     * (TCP 88 by default), checked like the KDC of the managed KDC and the trusts: never loopback, link-local,
     * unspecified, multicast, a name of the cluster, nor an address in disguise ({@code 0x7f.1}: {@code KerberosKdcs}).
     * The form only: the run resolves it under the destination policy ({@code KerberosRealmEgress}).
     */
    static String kdc(String raw) {
        String entry = raw.strip().toLowerCase(Locale.ROOT);
        String problem = graal.systems.system.KerberosKdcs.problem(entry);
        if (problem != null) {
            throw realmInvalid(problem);
        }
        return entry;
    }

    static List<String> enctypes(Object value) {
        List<String> raw = strings("enctypes", value);
        if (raw.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String entry : raw) {
            String e = entry.toLowerCase(Locale.ROOT);
            if (e.startsWith("rc4") || e.startsWith("arcfour") || e.startsWith("des") || e.equals("des3-cbc-sha1")) {
                throw realmInvalid("enctypes: RC4 and DES are refused, AES only (" + String.join(" ", KerberosRealm.AES) + ")");
            }
            if (!KerberosRealm.AES.contains(e)) {
                throw realmInvalid("enctypes must be among " + String.join(" ", KerberosRealm.AES));
            }
            out.add(e);
        }
        return List.copyOf(out);
    }

    static List<String> domainRealm(Object value) {
        List<String> raw = strings("domain_realm", value);
        if (raw.isEmpty()) {
            return null;
        }
        if (raw.size() > MAX_DOMAIN_REALM) {
            throw realmInvalid("domain_realm takes " + MAX_DOMAIN_REALM + " entries at most");
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String entry : raw) {
            String e = entry.toLowerCase(Locale.ROOT);
            String host = e.startsWith(".") ? e.substring(1) : e;
            if (host.isEmpty() || !graal.systems.core.net.DestinationPolicy.HOSTNAME.matcher(host).matches()) {
                throw realmInvalid("domain_realm entries must be a host (host.acme.fr) or a DNS suffix (.acme.fr)");
            }
            out.add(e);
        }
        return List.copyOf(out);
    }

    static Map<String, String> capaths(Object value, String realm) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw realmInvalid("capaths must be an object: target realm -> intermediate realm, or . for a direct trust");
        }
        if (map.isEmpty()) {
            return null;
        }
        if (map.size() > MAX_CAPATHS) {
            throw realmInvalid("capaths takes " + MAX_CAPATHS + " entries at most");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (!(e.getKey() instanceof String target) || !KerberosTrusts.PARTNER.matcher(target).matches()) {
                throw realmInvalid("capaths keys must be realms (DNS labels in UPPER case)");
            }
            if (target.equals(realm)) {
                throw realmInvalid("capaths: a realm needs no path to itself");
            }
            if (!(e.getValue() instanceof String via) || !(".".equals(via) || KerberosTrusts.PARTNER.matcher(via).matches())) {
                throw realmInvalid("capaths values must be a realm (DNS labels in UPPER case) or . for a direct trust");
            }
            out.put(target, via);
        }
        return out;
    }

    static Integer lifetime(String field, Object value) {
        if (value == null) {
            return null;
        }
        long seconds;
        if (value instanceof Integer || value instanceof Long || value instanceof Short) {
            seconds = ((Number) value).longValue();
        } else if (value instanceof java.math.BigInteger big && big.bitLength() < 63) {
            seconds = big.longValue();
        } else {
            throw realmInvalid(field + " must be an integer number of seconds");
        }
        if (seconds < KerberosRealm.MIN_LIFETIME || seconds > MAX_LIFETIME) {
            throw realmInvalid(field + " must be between " + KerberosRealm.MIN_LIFETIME + " and " + MAX_LIFETIME + " seconds");
        }
        return (int) seconds;
    }

    // --- identities ----------------------------------------------------------------------------------------------------

    @Override
    public Mono<Long> internalPurgeTenantIdentities(Tenant tenant) {
        return this.repository.purgeTenantIdentities(tenant.getId());
    }

    @Override
    public Flux<KerberosIdentity> findIdentities(Tenant tenant, Project project) {
        return this.rbac.doIfPermission(tenant, read(project), Mono.defer(() -> this.repository.findIdentities(tenant.getId(), project.getId())
                        .collectList().flatMap(list -> withManagedPrincipals(tenant, list))))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<KerberosIdentity> findIdentity(Tenant tenant, Project project, String identityId) {
        return this.rbac.doIfPermission(tenant, read(project), Mono.defer(() -> this.repository.findIdentity(tenant.getId(), project.getId(), identityId)
                .flatMap(i -> withManagedPrincipals(tenant, List.of(i)).map(List::getFirst))));
    }

    /** {@code run/<projectId>@<realm of the managed KDC>} on the managed identities (the KDC read once). */
    private Mono<List<KerberosIdentity>> withManagedPrincipals(Tenant tenant, List<KerberosIdentity> list) {
        if (list.stream().noneMatch(i -> KerberosIdentity.MANAGED.equals(i.getSource()))) {
            return Mono.just(list);
        }
        return this.kdcs.findKdc(tenant.getId()).map(Optional::of).defaultIfEmpty(Optional.empty()).map(kdc -> {
            kdc.ifPresent(k -> list.stream().filter(i -> KerberosIdentity.MANAGED.equals(i.getSource()))
                    .forEach(i -> i.setPrincipal("run/" + i.getProjectId() + "@" + k.getRealm())));
            return list;
        });
    }

    @Override
    public Mono<KerberosIdentity> createIdentity(Tenant tenant, Project project, Mono<Map<String, Object>> body) {
        return this.rbac.doIfPermission(tenant, edit(project), Mono.defer(() -> body
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .flatMap(request -> {
                    KerberosIdentity identity = shape(request);
                    Instant now = this.instantFactory.now();
                    identity.setId(UUID.randomUUID().toString());
                    identity.setTenantId(tenant.getId());
                    identity.setProjectId(project.getId());
                    identity.setCreated(now);
                    identity.setUpdated(now);
                    return resolve(tenant, project, identity, null)
                            .then(currentUser().defaultIfEmpty(""))
                            .flatMap(user -> {
                                identity.setOwner(user.isEmpty() ? null : user);
                                return refuseTakenIdentityName(tenant, project, identity.getName(), null)
                                        .then(Mono.defer(() -> this.repository.createIdentity(identity)))
                                        .onErrorMap(KerberosIdentityManager::isUniqueViolation,
                                                e -> StandardErrorCodes.KERBEROS_IDENTITY_ALREADY_EXISTS.conflict(identity.getName()));
                            });
                })
                .flatMap(created -> withManagedPrincipals(tenant, List.of(created)).map(List::getFirst))));
    }

    @Override
    public Mono<KerberosIdentity> updateIdentity(Tenant tenant, Project project, String identityId,
                                                 Function<KerberosIdentity, Mono<Map<String, Object>>> patch) {
        return this.rbac.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findIdentity(tenant.getId(), project.getId(), identityId)
                .flatMap(stored -> withManagedPrincipals(tenant, List.of(stored)).map(List::getFirst))
                .flatMap(old -> patch.apply(copy(old))
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .flatMap(request -> {
                            KerberosIdentity identity = shape(request);
                            identity.setId(old.getId());
                            identity.setTenantId(old.getTenantId());
                            identity.setProjectId(old.getProjectId());
                            identity.setOwner(old.getOwner());
                            identity.setCreated(old.getCreated());
                            identity.setUpdated(this.instantFactory.now());
                            return resolve(tenant, project, identity, old)
                                    .then(Mono.defer(() -> old.getName().equals(identity.getName()) ? Mono.<Void>empty()
                                            : refuseTakenIdentityName(tenant, project, identity.getName(), old.getId())))
                                    .then(Mono.defer(() -> this.repository.updateIdentity(identity)))
                                    .onErrorMap(KerberosIdentityManager::isUniqueViolation,
                                            e -> StandardErrorCodes.KERBEROS_IDENTITY_ALREADY_EXISTS.conflict(identity.getName()));
                        }))
                .flatMap(updated -> withManagedPrincipals(tenant, List.of(updated)).map(List::getFirst))));
    }

    @Override
    public Mono<Boolean> deleteIdentity(Tenant tenant, Project project, String identityId) {
        return this.rbac.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findIdentity(tenant.getId(), project.getId(), identityId)
                .flatMap(identity -> this.repository.countConnectionsOfIdentity(tenant.getId(), identity.getId())
                        .flatMap(used -> used > 0
                                ? Mono.<Boolean>error(StandardErrorCodes.KERBEROS_IDENTITY_IN_USE.conflict(identity.getName(), used))
                                : this.repository.deleteIdentity(tenant.getId(), project.getId(), identity.getId())
                                .onErrorMap(KerberosIdentityManager::isForeignKeyViolation,
                                        e -> StandardErrorCodes.KERBEROS_IDENTITY_IN_USE.conflict(identity.getName(), "a")))
                        .filter(Boolean::booleanValue))));
    }

    private Mono<Void> refuseTakenIdentityName(Tenant tenant, Project project, String name, String self) {
        return this.repository.findIdentities(tenant.getId(), project.getId())
                .filter(i -> i.getName().equals(name) && !i.getId().equals(self))
                .hasElements()
                .flatMap(taken -> taken ? Mono.error(StandardErrorCodes.KERBEROS_IDENTITY_ALREADY_EXISTS.conflict(name)) : Mono.empty());
    }

    /**
     * The FORM of an identity, nothing read: known fields only, name, source, and the field types.
     * Nothing of an infrastructure is read here (lot K3: {@link #clusterSecret}, after the right on the infrastructure).
     */
    static KerberosIdentity shape(Map<String, Object> request) {
        for (String key : request.keySet()) {
            if (!IDENTITY_FIELDS.contains(key) && !IDENTITY_READ_ONLY.contains(key)) {
                throw identityInvalid("unknown field " + cut(key));
            }
        }
        KerberosIdentity i = new KerberosIdentity();
        Object source = request.get("source");
        if (!(source instanceof String s) || !KerberosIdentity.SOURCES.contains(s)) {
            throw identityInvalid("source is required: keytab, password, cluster-secret or managed");
        }
        i.setSource(s);
        Object name = request.get("name");
        if (!(name instanceof String n) || !NAME.matcher(n.strip()).matches()) {
            throw identityInvalid("name is required: letters, digits, '_', '.', '-', 128 characters at most");
        }
        i.setName(n.strip());
        i.setPrincipal(text(request, "principal"));
        i.setRealmId(text(request, "realm_id"));
        i.setSecretId(text(request, "secret_id"));
        i.setInfrastructureId(text(request, "infrastructure_id"));
        i.setSecretName(text(request, "secret_name"));
        i.setSecretKey(text(request, "secret_key"));
        i.setContent(text(request, "content"));
        Object kvno = request.get("kvno");
        if (kvno != null && !(kvno instanceof Integer)) {
            throw identityInvalid("kvno must be an integer");
        }
        i.setKvno((Integer) kvno);
        String expires = text(request, "expires_at");
        if (expires != null) {
            try {
                i.setExpiresAt(java.time.OffsetDateTime.parse(expires).toInstant());
            } catch (DateTimeParseException e) {
                throw identityInvalid("expires_at must be a date-time (RFC 3339, e.g. 2027-01-31T00:00:00Z)");
            }
        }
        return i;
    }

    private static String text(Map<String, Object> request, String field) {
        Object value = request.get(field);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String s)) {
            throw identityInvalid(field + " must be a string");
        }
        return s.isBlank() ? null : s.strip();
    }

    /**
     * The rules of the source, then what they read: the realm, the managed KDC, the secret (right, labels), the keytab.
     * {@code old}: the identity before a PATCH — the secret is checked again, and the keytab read again, only when what it
     * proves changed (source, principal, realm, secret).
     */
    private Mono<Void> resolve(Tenant tenant, Project project, KerberosIdentity i, KerberosIdentity old) {
        if (KerberosIdentity.MANAGED.equals(i.getSource())) {
            if (i.getRealmId() != null || i.getSecretId() != null || i.getInfrastructureId() != null || i.getSecretName() != null
                    || i.getSecretKey() != null || i.getContent() != null) {
                return Mono.error(identityInvalid("source managed takes neither realm_id, secret_id, infrastructure_id, secret_name, "
                        + "secret_key nor content: the managed KDC of the tenant provides the principal run/<projectId>"));
            }
            i.setPrincipal(null);
            i.setKvno(null);
            i.setEnctypesObserved(null);
            i.setKvnoObservedAt(null);
            return this.kdcs.findKdc(tenant.getId())
                    .switchIfEmpty(Mono.error(() -> identityInvalid("source managed: the tenant has no managed Kerberos KDC (POST /kerberos/kdc)")))
                    .flatMap(kdc -> {
                        ManagedKdcSchedulerAdapter scheduler = this.kdcScheduler == null ? null : this.kdcScheduler.getIfAvailable();
                        if (scheduler == null || scheduler.unavailable() != null) {
                            return Mono.error(new FeatureDisabledException(ManagedKdcManager.FEATURE));
                        }
                        return Mono.<Void>empty();
                    });
        }
        if (KerberosIdentity.CLUSTER_SECRET.equals(i.getSource())) {
            return clusterSecret(tenant, i);
        }
        // keytab, password
        if (i.getInfrastructureId() != null || i.getSecretName() != null || i.getSecretKey() != null || i.getContent() != null) {
            return Mono.error(identityInvalid("source " + i.getSource() + " takes neither infrastructure_id, secret_name, secret_key nor content"));
        }
        if (i.getPrincipal() == null || !DataConnections.PRINCIPAL.matcher(i.getPrincipal()).matches()) {
            return Mono.error(identityInvalid("principal is required for source " + i.getSource() + ": name[/instance]@REALM"));
        }
        if (i.getRealmId() == null) {
            return Mono.error(identityInvalid("realm_id is required for source " + i.getSource() + " (GET /kerberos/realms)"));
        }
        if (i.getSecretId() == null || !DataConnections.SECRET_ID.matcher(i.getSecretId()).matches()) {
            return Mono.error(identityInvalid("secret_id is required for source " + i.getSource()
                    + ": a secret of the project labelled " + label(i.getSource()) + "=true and " + LowCodeCredentials.SECRET_REALM_LABEL + "=<REALM>"));
        }
        // kvno: observed in a keytab (read only), meaningless for a password.
        i.setKvno(null);
        i.setEnctypesObserved(null);
        i.setKvnoObservedAt(null);
        return this.repository.findRealm(tenant.getId(), i.getRealmId())
                .switchIfEmpty(Mono.defer(() -> this.kdcs.findKdc(tenant.getId())
                        .filter(kdc -> kdc.getId().equals(i.getRealmId()))
                        .flatMap(kdc -> Mono.<KerberosRealm>error(identityInvalid(
                                "realm_id designates the realm of the managed KDC: use the source managed")))
                        .switchIfEmpty(Mono.error(() -> identityInvalid("realm_id is not a realm of the tenant (GET /kerberos/realms)")))))
                .flatMap(realm -> {
                    String principalRealm = i.getPrincipal().substring(i.getPrincipal().lastIndexOf('@') + 1);
                    if (!principalRealm.equals(realm.getName())) {
                        return Mono.error(identityInvalid("principal must be in the realm of realm_id (@" + realm.getName() + ")"));
                    }
                    boolean unchanged = old != null && Objects.equals(old.getSource(), i.getSource())
                            && Objects.equals(old.getPrincipal(), i.getPrincipal()) && Objects.equals(old.getRealmId(), i.getRealmId())
                            && Objects.equals(old.getSecretId(), i.getSecretId());
                    if (unchanged) {
                        i.setKvno(old.getKvno());
                        i.setEnctypesObserved(old.getEnctypesObserved());
                        i.setKvnoObservedAt(old.getKvnoObservedAt());
                        return Mono.<Void>empty();
                    }
                    return secret(tenant, project, i, realm);
                });
    }

    /**
     * ADR 0114, lot K3: a {@code cluster-secret} identity. Its SHAPE (principal, declared realm, Secret name and
     * key,
     * content, DECLARED kvno), then the {@code /infrastructure/edit} permission on the infrastructure (403
     * otherwise, on
     * every write), then its PLACE ({@link KerberosClusterSecrets#placementProblem}). The Secret is NEVER read:
     * neither
     * vault nor Kubernetes API; a missing keytab is named at the first run ({@code
     * KERBEROS_KEYTAB_SECRET_NOT_FOUND}).
     */
    private Mono<Void> clusterSecret(Tenant tenant, KerberosIdentity i) {
        if (i.getSecretId() != null) {
            return Mono.error(identityInvalid("source cluster-secret takes no secret_id: the keytab or the tokens stay in a Secret of the "
                    + "namespace of the infrastructure, that graal never reads"));
        }
        if (i.getPrincipal() == null || !DataConnections.PRINCIPAL.matcher(i.getPrincipal()).matches()) {
            return Mono.error(identityInvalid("principal is required for source cluster-secret: name[/instance]@REALM"));
        }
        if (i.getRealmId() == null) {
            return Mono.error(identityInvalid("realm_id is required for source cluster-secret (GET /kerberos/realms)"));
        }
        if (i.getInfrastructureId() == null) {
            return Mono.error(identityInvalid("infrastructure_id is required for source cluster-secret: the infrastructure whose namespace "
                    + "holds the Secret (its runs only use the identity)"));
        }
        String problem = KerberosClusterSecrets.nameProblem(i.getSecretName());
        if (problem == null) {
            problem = KerberosClusterSecrets.keyProblem(i.getSecretKey());
        }
        if (problem != null) {
            return Mono.error(identityInvalid(problem));
        }
        if (i.getContent() == null) {
            i.setContent(KerberosIdentity.CONTENT_KEYTAB);
        }
        if (!KerberosIdentity.CONTENT_KEYTAB.equals(i.getContent()) && !KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(i.getContent())) {
            return Mono.error(identityInvalid("content must be keytab or delegation-token"));
        }
        if (i.getKvno() != null && i.getKvno() < 0) {
            return Mono.error(identityInvalid("kvno must be a positive integer (declared: graal never reads the keytab)"));
        }
        // DECLARED kvno, never observed: nothing is read.
        i.setEnctypesObserved(null);
        i.setKvnoObservedAt(null);
        String infrastructureId = i.getInfrastructureId();
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.INFRASTRUCTURE, infrastructureId, CommonActions.INFRASTRUCTURE_EDIT),
                        Mono.defer(() -> realmOf(tenant, i)))
                .flatMap(realm -> {
                    String principalRealm = i.getPrincipal().substring(i.getPrincipal().lastIndexOf('@') + 1);
                    if (!principalRealm.equals(realm.getName())) {
                        return Mono.error(identityInvalid("principal must be in the realm of realm_id (@" + realm.getName() + ")"));
                    }
                    return placement(tenant, infrastructureId);
                });
    }

    /** The DECLARED realm of the identity; that of the managed KDC: 400 (source managed); unknown: 400. */
    private Mono<KerberosRealm> realmOf(Tenant tenant, KerberosIdentity i) {
        return this.repository.findRealm(tenant.getId(), i.getRealmId())
                .switchIfEmpty(Mono.defer(() -> this.kdcs.findKdc(tenant.getId())
                        .filter(kdc -> kdc.getId().equals(i.getRealmId()))
                        .flatMap(kdc -> Mono.<KerberosRealm>error(identityInvalid(
                                "realm_id designates the realm of the managed KDC: use the source managed")))
                        .switchIfEmpty(Mono.error(() -> identityInvalid("realm_id is not a realm of the tenant (GET /kerberos/realms)")))));
    }

    /**
     * The place of the Secret: an infrastructure of the tenant, private, its own namespace and to itself only
     * (explicit 400 otherwise).
     */
    private Mono<Void> placement(Tenant tenant, String infrastructureId) {
        if (this.infrastructures == null) {
            return Mono.error(new FeatureDisabledException("kerberos.identity.cluster-secret"));
        }
        return this.infrastructures.findInfrastructureById(tenant, infrastructureId)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(found -> {
                    graal.systems.system.Infrastructure infrastructure = found.orElse(null);
                    String namespace = KerberosClusterSecrets.namespaceOf(infrastructure);
                    Mono<KerberosClusterSecrets.NamespaceSharing> others = namespace == null ? Mono.just(KerberosClusterSecrets.NamespaceSharing.NONE)
                            : this.infrastructures.namespaceSharing(infrastructure, namespace).defaultIfEmpty(KerberosClusterSecrets.NamespaceSharing.NONE);
                    return others.flatMap(n -> {
                        String problem = KerberosClusterSecrets.placementProblem(tenant, infrastructure, this.namespaces, n);
                        return problem == null ? Mono.<Void>empty() : Mono.error(identityInvalid(problem));
                    });
                });
    }

    private static String label(String source) {
        return KerberosIdentity.KEYTAB.equals(source) ? LowCodeCredentials.SECRET_KEYTAB_LABEL : LowCodeCredentials.SECRET_PASSWORD_LABEL;
    }

    /**
     * The secret: READ by the caller ({@code /secret/read}, 403 otherwise), bound to the project, labelled for its source
     * and its realm; a keytab is read (never logged, never kept: the decoded bytes are wiped).
     */
    private Mono<Void> secret(Tenant tenant, Project project, KerberosIdentity i, KerberosRealm realm) {
        String id = i.getSecretId();
        return this.rbac.doIfPermission(tenant, Scope.of(CommonActions.SECRET, id, CommonActions.SECRET_READ),
                        Mono.defer(() -> SystemAuthentications.runAsSystem(this.secrets.findSecretById(tenant, id), tenant.getId(), this.issuerOrigin)))
                .switchIfEmpty(Mono.error(() -> identityInvalid("secret " + id + " does not exist")))
                .flatMap(secret -> {
                    String problem = labelProblem(secret, project, i.getSource(), realm.getName());
                    if (problem != null) {
                        return Mono.error(identityInvalid("secret " + id + " " + problem));
                    }
                    if (secret.getData() == null || secret.getData().isBlank()) {
                        return Mono.error(identityInvalid("secret " + id + " has no value"));
                    }
                    if (KerberosIdentity.KEYTAB.equals(i.getSource())) {
                        observe(i, realm, secret);
                    }
                    return Mono.<Void>empty();
                });
    }

    /** Null when the labels of the secret bind it to the project, the source and the realm; otherwise why not. */
    static String labelProblem(Secret secret, Project project, String source, String realm) {
        Map<String, String> labels = secret.getLabels() == null ? Map.of() : secret.getLabels();
        if (labels.containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL) || graal.systems.system.HeldSecrets.isHeld(secret)) {
            return "is not a Kerberos secret of the project";
        }
        if (!project.getId().equals(labels.get(LowCodeCredentials.PROJECT_LABEL))) {
            return "is not bound to the project (label " + LowCodeCredentials.PROJECT_LABEL + ")";
        }
        boolean keytab = "true".equals(labels.get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
        boolean password = "true".equals(labels.get(LowCodeCredentials.SECRET_PASSWORD_LABEL));
        if (keytab && password) {
            return "carries both " + LowCodeCredentials.SECRET_KEYTAB_LABEL + " and " + LowCodeCredentials.SECRET_PASSWORD_LABEL;
        }
        if (KerberosIdentity.KEYTAB.equals(source) ? !keytab : !password) {
            return "must carry the label " + label(source) + "=true";
        }
        if (!realm.equals(labels.get(LowCodeCredentials.SECRET_REALM_LABEL))) {
            return "must carry the label " + LowCodeCredentials.SECRET_REALM_LABEL + "=" + realm;
        }
        return null;
    }

    /**
     * Reads the keytab of the secret (base64) for the principal of the identity: its kvno and encryption types. No key for
     * the principal, RC4 or DES keys only, or no key of the encryption types of the realm: 400. Every refusal is a fixed text.
     */
    void observe(KerberosIdentity i, KerberosRealm realm, Secret secret) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(secret.getData().replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw identityInvalid("secret " + secret.getId() + " is not a keytab (its value is not base64)");
        }
        try {
            KeytabFile keytab = KeytabFile.parse(bytes);
            KeytabFile.Observed seen = keytab.observe(i.getPrincipal())
                    .orElseThrow(() -> identityInvalid("the keytab of secret " + secret.getId()
                            + " holds no key for the principal (name and case must be exact)"));
            if (!seen.aes()) {
                throw identityInvalid("the keytab of secret " + secret.getId() + " holds RC4 or DES keys only for the principal: AES only");
            }
            if (seen.enctypes().stream().noneMatch(realm.effectiveEnctypes()::contains)) {
                throw identityInvalid("the keytab of secret " + secret.getId() + " holds no key of the encryption types of the realm ("
                        + String.join(" ", realm.effectiveEnctypes()) + ")");
            }
            i.setKvno(seen.kvno());
            i.setEnctypesObserved(seen.enctypes());
            i.setKvnoObservedAt(this.instantFactory.now());
        } catch (KeytabFile.InvalidKeytabException e) {
            throw identityInvalid("secret " + secret.getId() + ": " + e.getMessage());
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    // --- helpers -------------------------------------------------------------------------------------------------------

    private static String cut(String value) {
        String v = value.replaceAll("[^A-Za-z0-9_.-]", "?");
        return v.length() > 64 ? v.substring(0, 64) : v;
    }

    static boolean isUniqueViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            if (message.contains("uq_kerberos_realm_name") || message.contains("uq_kerberos_identity_name")) {
                return true;
            }
        }
        return false;
    }

    static boolean isForeignKeyViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            if (message.contains("fk_kerberos_identity_realm") || message.contains("fk_data_connection_kerberos_identity")) {
                return true;
            }
        }
        return false;
    }

    private static Mono<String> currentUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> a instanceof InternalAuthentication ia && ia.getUser() != null)
                .map(a -> ((InternalAuthentication) a).getUser().getId());
    }

    private static KerberosRealm copy(KerberosRealm r) {
        KerberosRealm c = new KerberosRealm();
        org.springframework.beans.BeanUtils.copyProperties(r, c);
        return c;
    }

    private static KerberosIdentity copy(KerberosIdentity i) {
        KerberosIdentity c = new KerberosIdentity();
        org.springframework.beans.BeanUtils.copyProperties(i, c);
        return c;
    }
}
