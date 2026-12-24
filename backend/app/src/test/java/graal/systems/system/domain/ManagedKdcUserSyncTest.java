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
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KdcRateLimits;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.ManagedKdcUserIssue;
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Lot DK1 (ADR 0125): synchronizing users with the managed KDC — principals created IN ADVANCE for the tenant's
 * people (same name, same freeze on {@code sub}, same cap as KG2b), explicit conflicts, revocation on
 * deactivation, restoration on reactivation (never an administrator's revocation), ONLY ONE patch of the
 * Deployment per round. The repository is in memory (semantics of the R2DBC repository), the mocked scheduler
 * counts its patches.
 */
class ManagedKdcUserSyncTest {

    private static final String ROOT = "ab".repeat(32);

    private InMemoryManagedKdcRepository repository;
    private ManagedKdcSchedulerAdapter scheduler;
    private ManagedKdcManager manager;
    private final List<User> users = new CopyOnWriteArrayList<>();
    /** Every list patched on the Deployment, as entries. */
    private final List<String> patches = new CopyOnWriteArrayList<>();
    private final AtomicBoolean patchFails = new AtomicBoolean();
    /** Review of DK1: the user names of the KEYCLOAK accounts, when they differ from graal's records. */
    private final Map<String, String> keycloakNames = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> disabledInKeycloak = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> brokers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** The subjects whose Keycloak account a round read. */
    private final List<String> accountReads = new CopyOnWriteArrayList<>();
    private KerberosUserDirectoryAdapter accounts;
    private SecretManagerInputPort secrets;
    private RbacService rbac;
    private TenantRegistryAdapter tenants;
    private final Tenant tenant = new Tenant();
    private ManagedKdc kdc;
    private int clock;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.repository = new InMemoryManagedKdcRepository();
        this.scheduler = Mockito.mock(ManagedKdcSchedulerAdapter.class);
        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            if (this.patchFails.get()) {
                return Mono.error(new IllegalStateException("apiserver mute"));
            }
            List<ManagedKdcPrincipal> list = inv.getArgument(2);
            ManagedKdc k = inv.getArgument(1);
            // Like KubernetesManagedKdcSchedulerAdapter.principals(kdc, list): without sso_users, no user principal.
            this.patches.add(list.stream().filter(p -> k.isSsoUsers() || !ManagedKdcPrincipal.USER.equals(p.getKind()))
                    .map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" ")));
            return Mono.empty();
        });
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any())).thenAnswer(inv -> {
            List<ManagedKdcPrincipal> list = inv.getArgument(2);
            String entries = list.stream().map(ManagedKdcPrincipal::entry).sorted().collect(Collectors.joining(" "));
            return Mono.just(!this.patches.isEmpty() && this.patches.getLast().equals(entries));
        });
        Mockito.when(this.scheduler.describe(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.tenants = tenants;
        this.tenant.setId("acme");
        this.tenant.setRealm("acme-realm");
        Mockito.when(tenants.findTenantById("acme")).thenReturn(Mono.just(this.tenant));
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        this.secrets = secrets;
        Secret root = new Secret();
        root.setData(Base64.getEncoder().encodeToString(ROOT.getBytes(StandardCharsets.US_ASCII)));
        Mockito.when(secrets.internalOpenHeldSecret(any(), eq("secret-1"))).thenReturn(Mono.just(root));
        RbacService rbac = Mockito.mock(RbacService.class);
        this.rbac = rbac;
        Mockito.when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        this.accounts = new KerberosUserDirectoryAdapter() {
            @Override
            public Mono<java.util.Set<String>> missingUsers(Tenant t, java.util.Collection<String> subjects) {
                return Mono.just(java.util.Set.of());
            }

            @Override
            public Mono<Map<String, Account>> accounts(Tenant t, java.util.Collection<String> subjects) {
                Map<String, Account> found = new java.util.LinkedHashMap<>();
                for (String subject : subjects) {
                    accountReads.add(subject);
                    users.stream().filter(u -> subject.equals(u.getRemoteUserId())).findFirst().ifPresent(u -> found.put(subject,
                            new Account(keycloakNames.getOrDefault(subject, u.getUsername()), !disabledInKeycloak.contains(subject), brokers.contains(subject))));
                }
                return Mono.just(found);
            }
        };
        this.manager = newManager();
        this.kdc = new ManagedKdc();
        this.kdc.setId("kdc-1");
        this.kdc.setTenantId("acme");
        this.kdc.setRealm("ACME.GRAAL");
        this.kdc.setRootSecretId("secret-1");
        this.kdc.setInfrastructureId("infra");
        this.kdc.setHost("kdc-x.ns.svc.cluster.local");
        this.kdc.setSsoUsers(true);
        this.repository.put(this.kdc);
        ManagedKdcPrincipal service = new ManagedKdcPrincipal();
        service.setId("svc-1");
        service.setKdcId("kdc-1");
        service.setTenantId("acme");
        service.setName("HTTP/svc.acme.test");
        service.setKind(ManagedKdcPrincipal.SERVICE);
        service.setCreated(Instant.EPOCH);
        this.repository.put(service);
    }

    /** A manager on the same rows: a new leader (its memory empty, the rows kept). */
    private ManagedKdcManager newManager() {
        ManagedKdcManager m = new ManagedKdcManager(this.repository, this.scheduler, this.secrets, this.rbac,
                () -> Instant.parse("2026-12-06T10:00:00Z").plusSeconds(this.clock++), "", this.tenants, null, this.accounts, "", KdcRateLimits.defaults());
        UserRepositoryAdapter directory = Mockito.mock(UserRepositoryAdapter.class);
        Mockito.when(directory.findUsers(any())).thenAnswer(inv -> Flux.fromIterable(new ArrayList<>(this.users)));
        m.setUsers(directory);
        return m;
    }

    private User user(String subject, String username, int createdSecond) {
        User u = new User();
        u.setId("u-" + subject);
        u.setRemoteUserId(subject);
        u.setUsername(username);
        u.setCreated(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(createdSecond));
        this.users.add(u);
        return u;
    }

    private List<String> sync() {
        return this.manager.syncDirectoryUsers().block(Duration.ofSeconds(30));
    }

    private ManagedKdcPrincipal principal(String subject) {
        return this.repository.bySubject(subject);
    }

    private List<ManagedKdcUserIssue> issues() {
        return this.repository.findUserIssues("acme", "kdc-1").collectList().block();
    }

    @Test
    @DisplayName("DK1: active people receive their principal BEFORE any certificate, name normalized and frozen to the sub; ONE patch for the round; a second round without change does not touch the cluster")
    void principalsAreCreatedInAdvanceInOnePatch() {
        user("sub-a", "Alice", 1);
        user("sub-b", "bob@acme.fr", 2);
        user("sub-e", "Éloïse.Roux", 3);
        User noRealm = user("sub-x", "nobody", 4);
        noRealm.setRemoteUserId(null);
        assertThat(sync()).containsExactly("acme: +3 -0 ~0 !0");
        assertThat(principal("sub-a").getName()).isEqualTo("alice");
        assertThat(principal("sub-b").getName()).isEqualTo("bob-acme.fr");
        assertThat(principal("sub-e").getName()).isEqualTo("eloise.roux");
        assertThat(this.repository.findUserNameBySubject("acme", "sub-b").block()).isEqualTo("bob-acme.fr");
        assertThat(this.patches).as("a single patch for three creations").hasSize(1);
        assertThat(this.patches.getFirst()).isEqualTo("HTTP/svc.acme.test:1 alice:1:sso bob-acme.fr:1:sso eloise.roux:1:sso");
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.patches).as("nothing has changed: no patch").hasSize(1);
        assertThat(this.repository.kdcs.get("acme").getUsersSyncedAt()).isNotNull();
    }

    @Test
    @DisplayName("DK1: sso_users false → nothing is created in advance, no patch; the round following activation creates")
    void nothingInAdvanceWithoutSsoUsers() {
        this.kdc.setSsoUsers(false);
        this.repository.put(this.kdc);
        user("sub-a", "alice", 1);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.repository.all()).noneMatch(p -> ManagedKdcPrincipal.USER.equals(p.getKind()));
        assertThat(this.patches).isEmpty();
        this.kdc.setSsoUsers(true);
        this.repository.put(this.kdc);
        assertThat(sync()).containsExactly("acme: +1 -0 ~0 !0");
        assertThat(this.patches).hasSize(1);
    }

    @Test
    @DisplayName("DK1: two subs that normalize identically — the FIRST to arrive keeps the name, the other is named (name_taken) and visible; invalid name (name_invalid); frozen name of a departed person: taken")
    void conflictsAreNamed() {
        user("sub-1", "alice@acme.fr", 1);
        user("sub-2", "alice-acme.fr", 2);
        user("sub-3", "jean dupont", 3);
        user("sub-4", "carol", 4);
        this.repository.bind("acme", "carol", "sub-old");
        sync();
        assertThat(principal("sub-1").getName()).isEqualTo("alice-acme.fr");
        assertThat(principal("sub-2")).isNull();
        assertThat(principal("sub-3")).isNull();
        assertThat(principal("sub-4")).as("the name carol stays with sub-old, even after leaving").isNull();
        List<ManagedKdcUserIssue> issues = issues();
        assertThat(issues).extracting(ManagedKdcUserIssue::getUserId, ManagedKdcUserIssue::getName, ManagedKdcUserIssue::getReason)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("u-sub-2", "alice-acme.fr", ManagedKdcUserIssue.NAME_TAKEN),
                        org.assertj.core.groups.Tuple.tuple("u-sub-3", null, ManagedKdcUserIssue.NAME_INVALID),
                        org.assertj.core.groups.Tuple.tuple("u-sub-4", "carol", ManagedKdcUserIssue.NAME_TAKEN));
        Instant since = issues.getFirst().getSince();
        sync();
        assertThat(issues()).hasSize(3);
        assertThat(issues().stream().filter(i -> i.getUserId().equals(issues.getFirst().getUserId())).findFirst().orElseThrow().getSince())
                .as("the 'since' value kept from one round to the next").isEqualTo(since);
        // The first one leaves: the second does NOT take their name (never reassigned).
        this.users.removeIf(u -> "sub-1".equals(u.getRemoteUserId()));
        sync();
        assertThat(principal("sub-2")).isNull();
        assertThat(issues()).extracting(ManagedKdcUserIssue::getUserId).contains("u-sub-2");
    }

    @Test
    @DisplayName("DK1: cap of 500 — the 501st is refused and NAMED (limit), the other 500 created, a single patch, no global failure")
    void theCapRefusesByName() {
        for (int i = 0; i < 501; i++) {
            user("sub-" + i, "user" + i, i);
        }
        assertThat(sync()).containsExactly("acme: +500 -0 ~0 !1");
        assertThat(this.repository.countActiveUserPrincipals("acme", "kdc-1").block()).isEqualTo(500L);
        assertThat(issues()).singleElement().satisfies(i -> {
            assertThat(i.getUserId()).isEqualTo("u-sub-500");
            assertThat(i.getReason()).isEqualTo(ManagedKdcUserIssue.LIMIT);
            assertThat(i.getName()).isEqualTo("user500");
        });
        assertThat(this.patches).hasSize(1);
        // A slot frees up (deactivation): the 501st comes in at the next round, still a single patch.
        this.users.getFirst().setLocked(true);
        assertThat(sync()).containsExactly("acme: +1 -1 ~0 !0");
        assertThat(principal("sub-500")).isNotNull();
        assertThat(this.patches).hasSize(2);
    }

    @Test
    @DisplayName("DK1: deactivation (record locked, SCIM active false) → revoked (directory), one patch; reactivation → restored; an administrator revocation remains, even when reactivated")
    void revokedAtTheDeactivationAndRestoredAtTheReactivation() {
        User alice = user("sub-a", "alice", 1);
        User bob = user("sub-b", "bob", 2);
        sync();
        assertThat(this.patches).hasSize(1);
        alice.setLocked(true);
        bob.setLocked(true);
        assertThat(sync()).containsExactly("acme: +0 -2 ~0 !0");
        assertThat(principal("sub-a").isRetired()).isTrue();
        assertThat(principal("sub-a").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_DIRECTORY);
        assertThat(this.patches).hasSize(2);
        assertThat(this.patches.getLast()).isEqualTo("HTTP/svc.acme.test:1");
        // bob reactivated but revoked in the meantime by the administrator: never restored by the round.
        this.repository.principals.get(principal("sub-b").getId()).setRetiredReason(ManagedKdcPrincipal.REVOKED_BY_ADMIN);
        alice.setLocked(false);
        bob.setLocked(false);
        assertThat(sync()).containsExactly("acme: +0 -0 ~1 !0");
        assertThat(principal("sub-a").isRetired()).isFalse();
        assertThat(principal("sub-a").getRetiredReason()).isNull();
        assertThat(principal("sub-a").getName()).as("the same name").isEqualTo("alice");
        assertThat(principal("sub-b").isRetired()).isTrue();
        assertThat(this.patches).hasSize(3);
        assertThat(this.patches.getLast()).isEqualTo("HTTP/svc.acme.test:1 alice:1:sso");
        // An account deleted from Keycloak (reason deleted) is never restored either.
        this.repository.principals.get(principal("sub-a").getId()).setRetired(true);
        this.repository.principals.get(principal("sub-a").getId()).setRetiredReason(ManagedKdcPrincipal.REVOKED_DELETED);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(principal("sub-a").isRetired()).isTrue();
    }

    @Test
    @DisplayName("DK1: a person REMOVED from graal (SCIM DELETE) is revoked (directory) and restored if they come back; guard against mass removal: max(5, 1/5)")
    void removedPersonsAndTheMassGuard() {
        for (int i = 0; i < 7; i++) {
            user("sub-" + i, "user" + i, i);
        }
        sync();
        User gone = this.users.removeFirst();
        assertThat(sync()).containsExactly("acme: +0 -1 ~0 !0");
        assertThat(principal("sub-0").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_DIRECTORY);
        this.users.addFirst(gone);
        assertThat(sync()).containsExactly("acme: +0 -0 ~1 !0");
        // Everyone disappears at once (realm recreated, directory outage): nothing is removed.
        this.users.clear();
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.repository.countActiveUserPrincipals("acme", "kdc-1").block()).isEqualTo(7L);
        // …but an explicit deactivation still goes through, even in large numbers.
        for (int i = 0; i < 7; i++) {
            user("sub-" + i, "user" + i, i).setLocked(true);
        }
        assertThat(sync()).containsExactly("acme: +0 -7 ~0 !0");
    }

    @Test
    @DisplayName("DK1: a refused patch is replayed on the next round, even without change; a tenant without a realm or the platform's tenant is never followed")
    void aRefusedPatchIsPlayedAgain() {
        user("sub-a", "alice", 1);
        this.patchFails.set(true);
        assertThat(sync()).containsExactly("acme: +1 -0 ~0 !0");
        assertThat(this.patches).isEmpty();
        this.patchFails.set(false);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.patches).hasSize(1);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.patches).hasSize(1);
        this.tenant.setRealm(graal.systems.core.SharedConstants.ADMIN_REALM);
        user("sub-b", "bob", 2);
        assertThat(sync()).isEmpty();
        assertThat(principal("sub-b")).isNull();
    }

    @Test
    @DisplayName("DK1: the me/certificate path remains valid — a newcomer between two rounds gets their principal at the first certificate, which the next round does not recreate; a principal revoked by the directory is restored at the reactivated person's certificate")
    void theCertificatePathStillWorks() throws Exception {
        this.manager.setCliClientId("graal-cli");
        User carole = user("sub-c", "carole", 1);
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        String key = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(generator.generateKeyPair().getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").issuer("http://keycloak.graal.test/realms/acme-realm").subject("sub-c")
                .claim("azp", "graal-cli").claim("preferred_username", "carole").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
        InternalAuthentication auth = new InternalAuthentication("acme", AuthenticationType.USER, carole, jwt, null, false, null);
        var certificate = this.manager.issueCertificate(this.tenant, Mono.just(Map.<String, Object>of("public_key", key)))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)).block(Duration.ofSeconds(10));
        assertThat(certificate.principal()).isEqualTo("carole@ACME.GRAAL");
        assertThat(this.patches).hasSize(1);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.patches).as("the round does not repatch what the certificate already set").hasSize(1);

        // Revoked by the directory (deactivated), then reactivated: their certificate restores them without waiting for
        // the round.
        carole.setLocked(true);
        sync();
        assertThat(principal("sub-c").isRetired()).isTrue();
        carole.setLocked(false);
        certificate = this.manager.issueCertificate(this.tenant, Mono.just(Map.<String, Object>of("public_key", key)))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)).block(Duration.ofSeconds(10));
        assertThat(certificate.principal()).isEqualTo("carole@ACME.GRAAL");
        assertThat(principal("sub-c").isRetired()).isFalse();

        // Revoked by the ADMINISTRATOR: 409 KERBEROS_USER_REVOKED, as before DK1.
        this.manager.deletePrincipal(this.tenant, principal("sub-c").getId()).block();
        try {
            this.manager.issueCertificate(this.tenant, Mono.just(Map.<String, Object>of("public_key", key)))
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)).block(Duration.ofSeconds(10));
            throw new AssertionError("409 expected");
        } catch (InternalException e) {
            assertThat(e.getError().getCode()).isEqualTo("KERBEROS_USER_REVOKED");
        }
        assertThat(principal("sub-c").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_ADMIN);
    }

    @Test
    @DisplayName("DK1: pure plan() — active but locked → revoked, removed → absent, revoked by the directory and active → restored, without principal → created if sso_users")
    void thePlan() {
        ManagedKdcPrincipal a = new ManagedKdcPrincipal();
        a.setId("pa");
        a.setName("a");
        a.setKind(ManagedKdcPrincipal.USER);
        a.setUserSubject("sa");
        ManagedKdcPrincipal b = new ManagedKdcPrincipal();
        b.setId("pb");
        b.setName("b");
        b.setKind(ManagedKdcPrincipal.USER);
        b.setUserSubject("sb");
        b.setRetired(true);
        b.setRetiredReason(ManagedKdcPrincipal.REVOKED_BY_DIRECTORY);
        ManagedKdcPrincipal gone = new ManagedKdcPrincipal();
        gone.setId("pg");
        gone.setName("g");
        gone.setKind(ManagedKdcPrincipal.USER);
        gone.setUserSubject("sg");
        List<ManagedKdcManager.Person> persons = List.of(
                new ManagedKdcManager.Person("ua", "sa", "a", false, null),
                new ManagedKdcManager.Person("ub", "sb", "b", true, null),
                new ManagedKdcManager.Person("uc", "sc", "c", true, null));
        ManagedKdcManager.Plan plan = ManagedKdcManager.plan(true, persons, List.of(a, b, gone));
        assertThat(plan.locked()).extracting(ManagedKdcPrincipal::getId).containsExactly("pa");
        assertThat(plan.absent()).extracting(ManagedKdcPrincipal::getId).containsExactly("pg");
        assertThat(plan.restore()).extracting(ManagedKdcPrincipal::getId).containsExactly("pb");
        assertThat(plan.create()).extracting(ManagedKdcManager.Person::subject).containsExactly("sc");
        assertThat(ManagedKdcManager.plan(false, persons, List.of(a, b, gone)).create()).isEmpty();
    }

    // --- review of DK1 (2026-12-06) -------------------------------------------------------------------------------------

    private InternalAuthentication cli(User user) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").issuer("http://keycloak.graal.test/realms/acme-realm").subject(user.getRemoteUserId())
                .claim("azp", "graal-cli").claim("preferred_username", this.keycloakNames.getOrDefault(user.getRemoteUserId(), user.getUsername()))
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
        return new InternalAuthentication("acme", AuthenticationType.USER, user, jwt, null, false, null);
    }

    private static String publicKey() throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(generator.generateKeyPair().getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
    }

    private String certificateCode(User user, String key) {
        try {
            this.manager.issueCertificate(this.tenant, Mono.just(Map.<String, Object>of("public_key", key)))
                    .contextWrite(ReactiveSecurityContextHolder.withAuthentication(cli(user))).block(Duration.ofSeconds(10));
            return null;
        } catch (InternalException e) {
            return e.getError().getCode();
        }
    }

    @Test
    @DisplayName("DK1 review no. 1 (blocker): administrator DELETE of a principal ALREADY revoked by the directory → 204, reason admin; on unlock the round does NOT restore it, nor does their certificate; only …/restore; `deleted` stays `deleted`")
    void anAdministratorsDeleteOfARevokedPrincipalSticks() throws Exception {
        this.manager.setCliClientId("graal-cli");
        User alice = user("sub-a", "alice", 1);
        user("sub-d", "dora", 2);
        sync();
        String id = principal("sub-a").getId();
        alice.setLocked(true);
        assertThat(sync()).containsExactly("acme: +0 -1 ~0 !0");
        assertThat(principal("sub-a").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_DIRECTORY);
        int patches = this.patches.size();

        // The administrator's DELETE of the revoked principal: found (no longer a 404), revoked by the administrator now.
        assertThat(this.manager.deletePrincipal(this.tenant, id).block()).isTrue();
        assertThat(principal("sub-a").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_ADMIN);
        assertThat(this.patches).as("already out of the KDC: no patch").hasSize(patches);

        // Unlocked: neither the round nor her certificate put it back.
        alice.setLocked(false);
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(principal("sub-a").isRetired()).isTrue();
        assertThat(this.patches.getLast()).doesNotContain("alice:");
        assertThat(certificateCode(alice, publicKey())).isEqualTo("KERBEROS_USER_REVOKED");
        assertThat(principal("sub-a").isRetired()).isTrue();
        // Only the administrator's restore.
        assertThat(this.manager.restorePrincipal(this.tenant, id).block().isRetired()).isFalse();

        // Gone from Keycloak (deleted), then the administrator's DELETE: it stays `deleted`.
        String dora = principal("sub-d").getId();
        this.repository.revokeUserPrincipal("acme", "kdc-1", dora, ManagedKdcPrincipal.REVOKED_DELETED).block();
        assertThat(this.manager.deletePrincipal(this.tenant, dora).block()).isTrue();
        assertThat(principal("sub-d").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_DELETED);
        // A principal that does not exist: still empty (404).
        assertThat(this.manager.deletePrincipal(this.tenant, "nope").block()).isNull();
    }

    @Test
    @DisplayName("DK1 review no. 6: `deleted` overrides `directory` — disabled in graal then deleted from Keycloak, reactivating the person never restores it")
    void deletedWinsOverDirectory() {
        User alice = user("sub-a", "alice", 1);
        sync();
        alice.setLocked(true);
        sync();
        String id = principal("sub-a").getId();
        String before = principal("sub-a").getProxyId();
        assertThat(this.repository.revokeUserPrincipal("acme", "kdc-1", id, ManagedKdcPrincipal.REVOKED_DELETED).block()).isTrue();
        assertThat(principal("sub-a").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_DELETED);
        assertThat(principal("sub-a").getProxyId()).isNotEqualTo(before);
        // `directory` never replaces another reason.
        assertThat(this.repository.revokeUserPrincipal("acme", "kdc-1", id, ManagedKdcPrincipal.REVOKED_BY_DIRECTORY).block()).isFalse();
        alice.setLocked(false);
        sync();
        assertThat(principal("sub-a").isRetired()).isTrue();
    }

    @Test
    @DisplayName("DK1 review no. 2: the name is that of the KEYCLOAK account, never that of the local record (editable); reserved names (hdfs, root, admin…) → name_invalid; part before the '/' of a service or run principal → name_taken; a service does not take a person's name")
    void theNameIsTheKeycloakAccounts() {
        User mallory = user("sub-m", "mallory", 1);
        this.keycloakNames.put("sub-m", "Martine.Durand");
        user("sub-h", "hdfs", 2);
        user("sub-r", "root", 3);
        user("sub-y", "yarn@corp", 4);
        ManagedKdcPrincipal service = new ManagedKdcPrincipal();
        service.setId("svc-2");
        service.setKdcId("kdc-1");
        service.setTenantId("acme");
        service.setName("etl/host.acme.test");
        service.setKind(ManagedKdcPrincipal.SERVICE);
        service.setCreated(Instant.EPOCH);
        this.repository.put(service);
        user("sub-e", "etl", 5);
        user("sub-run", "run", 6);
        sync();
        assertThat(principal("sub-m").getName()).as("the Keycloak account, not the record").isEqualTo("martine.durand");
        assertThat(principal("sub-h")).isNull();
        assertThat(principal("sub-r")).isNull();
        assertThat(principal("sub-y").getName()).as("yarn-corp is not reserved").isEqualTo("yarn-corp");
        assertThat(principal("sub-e")).isNull();
        assertThat(issues()).extracting(ManagedKdcUserIssue::getUserId, ManagedKdcUserIssue::getReason).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("u-sub-h", ManagedKdcUserIssue.NAME_INVALID),
                org.assertj.core.groups.Tuple.tuple("u-sub-r", ManagedKdcUserIssue.NAME_INVALID),
                org.assertj.core.groups.Tuple.tuple("u-sub-run", ManagedKdcUserIssue.NAME_INVALID),
                org.assertj.core.groups.Tuple.tuple("u-sub-e", ManagedKdcUserIssue.NAME_TAKEN));
        for (String reserved : List.of("root", "admin", "hdfs", "yarn", "mapred", "hive", "spark", "trino", "kafka", "zookeeper", "postgres",
                "hbase", "impala", "livy", "oozie", "ranger", "knox", "HTTP", "nn", "dn", "run", "host")) {
            assertThat(graal.systems.system.KerberosUserSso.normalise(reserved)).as(reserved).isEmpty();
        }
        // The local record renamed: nothing changes (the name is frozen to the sub, taken from Keycloak).
        mallory.setUsername("admin");
        sync();
        assertThat(principal("sub-m").getName()).isEqualTo("martine.durand");
        // A service never takes the name of a person: 409.
        try {
            this.manager.createPrincipal(this.tenant, Mono.just(Map.<String, Object>of("name", "yarn-corp/host.acme.test"))).block();
            throw new AssertionError("409 expected");
        } catch (InternalException e) {
            assertThat(e.getError().getCode()).isEqualTo("KERBEROS_KDC_INVALID");
            assertThat(e.getError().toString()).contains("user principal");
        }
        assertThat(this.repository.findPrincipalByName("acme", "kdc-1", "yarn-corp/host.acme.test").block()).isNull();
    }

    @Test
    @DisplayName("DK1 review no. 6: admin broker account (platform administrator) and account disabled in Keycloak: never created in advance; two records for the same sub: one locked one is enough")
    void brokerAccountsAndDuplicateRecords() {
        user("sub-adm", "platform-admin", 1);
        this.brokers.add("sub-adm");
        user("sub-off", "offline", 2);
        this.disabledInKeycloak.add("sub-off");
        User first = user("sub-dup", "dup", 3);
        User second = user("sub-dup", "dup-bis", 4);
        second.setId("u-sub-dup-2");
        assertThat(sync()).containsExactly("acme: +1 -0 ~0 !0");
        assertThat(principal("sub-adm")).isNull();
        assertThat(principal("sub-off")).isNull();
        assertThat(principal("sub-dup").getName()).as("the account of the oldest record").isEqualTo("dup");
        this.accountReads.clear();
        sync();
        assertThat(this.accountReads).as("the admin broker is no longer reread").doesNotContain("sub-adm");
        second.setLocked(true);
        assertThat(sync()).containsExactly("acme: +0 -1 ~0 !0");
        assertThat(principal("sub-dup").isRetired()).isTrue();
        assertThat(first.isLocked()).isFalse();
    }

    @Test
    @DisplayName("DK1 review no. 3: a failed patch stays 'to push' IN THE DATABASE — a new leader (empty memory) pushes it again; success: mark cleared, no more patch")
    void aRefusedPatchSurvivesALeaderChange() {
        user("sub-a", "alice", 1);
        this.patchFails.set(true);
        assertThat(sync()).containsExactly("acme: +1 -0 ~0 !0");
        assertThat(this.patches).isEmpty();
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).as("marked in the database").isNotNull();
        // Two more refused rounds on the same leader (WARN from the third).
        sync();
        sync();
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).isNotNull();
        // The leader changes: a new manager, the same rows.
        this.patchFails.set(false);
        this.manager = newManager();
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !0");
        assertThat(this.patches).hasSize(1);
        assertThat(this.patches.getFirst()).contains("alice:1:sso");
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).isNull();
        sync();
        assertThat(this.patches).hasSize(1);
        // A patch refused on another path (an administrator's DELETE) is pushed by the next round as well.
        this.patchFails.set(true);
        try {
            this.manager.deletePrincipal(this.tenant, principal("sub-a").getId()).block();
        } catch (RuntimeException expected) {
            // the administrator gets the error of the patch
        }
        this.patchFails.set(false);
        sync();
        assertThat(this.patches).hasSize(2);
        assertThat(this.patches.getLast()).doesNotContain("alice:");
    }

    @Test
    @DisplayName("DK1 review no. 4: a stuck patch does not stop the round of the other tenants (timeout per KDC); the list stays to be pushed and goes on the next round")
    void aStuckPatchDoesNotHoldTheOthers() {
        this.manager.setUserSyncKdcTimeout(Duration.ofMillis(500));
        Tenant beta = new Tenant();
        beta.setId("beta");
        beta.setRealm("beta-realm");
        Mockito.when(this.tenants.findTenantById("beta")).thenReturn(Mono.just(beta));
        ManagedKdc other = new ManagedKdc();
        other.setId("kdc-2");
        other.setTenantId("beta");
        other.setRealm("BETA.GRAAL");
        other.setInfrastructureId("infra");
        other.setSsoUsers(true);
        this.repository.put(other);
        AtomicBoolean stuck = new AtomicBoolean(true);
        List<String> patchedKdcs = new CopyOnWriteArrayList<>();
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            ManagedKdc k = inv.getArgument(1);
            if ("kdc-1".equals(k.getId()) && stuck.get()) {
                return Mono.never();
            }
            patchedKdcs.add(k.getId());
            return Mono.empty();
        });
        user("sub-a", "alice", 1);
        long start = System.nanoTime();
        List<String> done = sync();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(done).as("beta finished, acme abandoned for this round").containsExactly("beta: +1 -0 ~0 !0");
        assertThat(patchedKdcs).containsExactly("kdc-2");
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).isNotNull();
        stuck.set(false);
        sync();
        assertThat(patchedKdcs).contains("kdc-1");
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).isNull();
    }

    @Test
    @DisplayName("DK1 review no. 4: `limit` is not retried while the KDC serves 500 users (neither Keycloak nor lock); a slot freed: retried")
    void limitIsNotTriedAgainWhileFull() {
        for (int i = 0; i < 501; i++) {
            user("sub-" + i, "user" + i, i);
        }
        assertThat(sync()).containsExactly("acme: +500 -0 ~0 !1");
        this.accountReads.clear();
        assertThat(sync()).containsExactly("acme: +0 -0 ~0 !1");
        assertThat(this.accountReads).as("neither Keycloak nor lock for the 501st").isEmpty();
        assertThat(issues()).singleElement().satisfies(i -> assertThat(i.getName()).isEqualTo("user500"));
        this.users.getFirst().setLocked(true);
        assertThat(sync()).containsExactly("acme: +1 -1 ~0 !0");
        assertThat(this.accountReads).containsExactly("sub-500");
    }

    @Test
    @DisplayName("observed on dev: a KDC deleted during its round is skipped without error or leftover; a transient database failure (55P03, 57014, pool) is recognized as such")
    void aKdcDeletedDuringItsRoundIsSkipped() {
        user("sub-a", "alice", 1);
        this.manager.setUserSyncKdcTimeout(Duration.ofMillis(500));
        // The KDC is deleted while its round waits on the cluster: the round is abandoned (its deadline) and skipped.
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenAnswer(inv -> {
            this.repository.deleteKdc("acme", "kdc-1").block();
            return Mono.never();
        });
        assertThat(sync()).isEmpty();
        assertThat(this.repository.kdc("acme")).isNull();
        assertThat(this.repository.findUserIssues("acme", "kdc-1").collectList().block()).isEmpty();

        io.r2dbc.spi.R2dbcException lockTimeout = new io.r2dbc.spi.R2dbcNonTransientResourceException("canceling statement due to lock timeout", "55P03");
        assertThat(ManagedKdcManager.transientFailure(new org.springframework.dao.DataAccessResourceFailureException("x", lockTimeout))).isTrue();
        assertThat(ManagedKdcManager.transientFailure(new RuntimeException(new io.r2dbc.spi.R2dbcNonTransientResourceException("timeout", "57014")))).isTrue();
        assertThat(ManagedKdcManager.transientFailure(new java.util.concurrent.TimeoutException())).isTrue();
        assertThat(ManagedKdcManager.transientFailure(new IllegalStateException("bug"))).isFalse();
        assertThat(ManagedKdcManager.transientFailure(new io.r2dbc.spi.R2dbcDataIntegrityViolationException("dup", "23505"))).isFalse();
    }

    @Test
    @DisplayName("DK1 review no. 6: on restoration through me/certificate, the record is REREAD — locked in the meantime (token older than the lock): 409, nothing restored")
    void theCertificateReadsTheLockAgainBeforeRestoring() throws Exception {
        this.manager.setCliClientId("graal-cli");
        User carole = user("sub-c", "carole", 1);
        sync();
        carole.setLocked(true);
        sync();
        // The authentication was made BEFORE the lock (its user object still unlocked); the records of graal say locked.
        User stale = new User();
        stale.setId(carole.getId());
        stale.setRemoteUserId("sub-c");
        stale.setUsername("carole");
        assertThat(certificateCode(stale, publicKey())).isEqualTo("KERBEROS_USER_REVOKED");
        assertThat(principal("sub-c").isRetired()).isTrue();
    }

    @Test
    @DisplayName("DK1 review no. 5: me/client-config returns the USER's proxyId (never that of the KDC); a newcomer receives their row and the KDC is marked to push; renewed on revocation and restoration")
    void clientConfigRendersTheUsersOwnProxyId() {
        this.manager.setProxyPublicUrl("https://app.graal.test");
        this.kdc.setProxyId("f".repeat(32));
        this.repository.put(this.kdc);
        User alice = user("sub-a", "alice", 1);
        var config = this.manager.clientConfig(this.tenant)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(cli(alice))).block(Duration.ofSeconds(10));
        String first = principal("sub-a").getProxyId();
        assertThat(first).matches("^[0-9a-f]{32}$").isNotEqualTo(this.kdc.getProxyId());
        assertThat(config.proxyUrl()).isEqualTo("https://app.graal.test/api/v1/kerberos/kdcproxy/" + first);
        assertThat(config.krb5Conf()).contains("kdc = https://app.graal.test/api/v1/kerberos/kdcproxy/" + first).doesNotContain("f".repeat(32));
        assertThat(this.patches).as("client-config does not patch").isEmpty();
        assertThat(this.repository.kdc("acme").getPrincipalsPendingSince()).as("the next round will push their row").isNotNull();
        sync();
        assertThat(this.patches.getLast()).contains("alice:1:sso");
        alice.setLocked(true);
        sync();
        String revoked = principal("sub-a").getProxyId();
        assertThat(revoked).isNotEqualTo(first);
        alice.setLocked(false);
        sync();
        assertThat(principal("sub-a").getProxyId()).isNotEqualTo(first).isNotEqualTo(revoked);
    }
}
