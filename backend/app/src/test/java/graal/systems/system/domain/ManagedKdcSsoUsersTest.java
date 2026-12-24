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
import graal.systems.core.ConflictException;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Secret;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.KdcPkinit;
import graal.systems.system.KdcPkinitTest;
import graal.systems.system.KerberosUserSso;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.adapter.ManagedKdcRepositoryAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Lot KG2b (ADR 0114 addendum): {@code PATCH /kerberos/kdc}, {@code me/client-config}, {@code me/certificate} — who may ask
 * (a human user of the tenant's realm, never a machine token), in which order the refusals come (404, 501, 409, before the
 * body), where the principal comes from (the token, never the body), the frozen name, the cap, the key.
 */
class ManagedKdcSsoUsersTest {

    private static final String ROOT = "cd".repeat(32);
    private static final String REALM = "ACME.GRAAL";

    private ManagedKdcRepositoryAdapter repository;
    private ManagedKdcSchedulerAdapter scheduler;
    private RbacService rbac;
    private ManagedKdcManager manager;
    private final Tenant tenant = new Tenant();
    private final ManagedKdc kdc = new ManagedKdc();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.repository = Mockito.mock(ManagedKdcRepositoryAdapter.class);
        // Lot KG3: the per-KDC patch lock (in the database) lets the work through as is.
        Mockito.lenient().when(this.repository.underKdcLock(Mockito.any(), Mockito.any())).thenAnswer(inv -> inv.getArgument(1));
        this.scheduler = Mockito.mock(ManagedKdcSchedulerAdapter.class);
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        this.manager = new ManagedKdcManager(this.repository, this.scheduler, secrets, this.rbac, Instant::now, "");
        this.tenant.setId("acme");
        this.tenant.setRealm("acme-realm");
        this.kdc.setId("kdc-1");
        this.kdc.setTenantId("acme");
        this.kdc.setRealm(REALM);
        this.kdc.setRootSecretId("secret-1");
        this.kdc.setInfrastructureId("infra");
        this.kdc.setHost("kdc-x.ns.svc.cluster.local");
        this.kdc.setSsoUsers(true);
        Secret root = new Secret();
        root.setData(Base64.getEncoder().encodeToString(ROOT.getBytes(StandardCharsets.US_ASCII)));
        Mockito.when(secrets.internalOpenHeldSecret(any(), eq("secret-1"))).thenReturn(Mono.just(root));
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        Mockito.when(this.repository.touchKdc(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.findUserPrincipalBySubject(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.findPrincipalByName(any(), any(), any())).thenReturn(Mono.empty());
        // Review of DK1: no run or service principal shadows a user name here; the "list to push" mark is a no-op.
        Mockito.when(this.repository.nameShadowsAServicePrincipal(any(), any(), any())).thenReturn(Mono.just(false));
        Mockito.when(this.repository.markPrincipalsPending(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.databaseNow()).thenReturn(Mono.just(java.time.Instant.EPOCH));
        Mockito.when(this.repository.findUserNameBySubject(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.repository.bindUserName(any(), any(), any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        Mockito.when(this.repository.countActiveUserPrincipals(any(), any())).thenReturn(Mono.just(3L));
        Mockito.when(this.repository.createPrincipal(any())).thenAnswer(inv -> Mono.just(inv.getArgument(0)));
        // Lot KG2c: creating a user goes through the account under lock; here, the account then createPrincipal.
        Mockito.when(this.repository.createUserPrincipal(any(), Mockito.anyInt())).thenAnswer(inv -> {
            ManagedKdcPrincipal p = inv.getArgument(0);
            int max = inv.getArgument(1);
            return this.repository.countActiveUserPrincipals(p.getTenantId(), p.getKdcId())
                    .flatMap(n -> n >= max ? Mono.<ManagedKdcPrincipal>error(new ManagedKdcRepositoryAdapter.UserLimitReached())
                            : this.repository.createPrincipal(p));
        });
        Mockito.when(this.repository.findPrincipals(any(), any())).thenReturn(Flux.empty());
        Mockito.when(this.scheduler.describe(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.scheduler.locate(any(), any())).thenAnswer(inv -> Mono.just(inv.getArgument(1)));
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any())).thenReturn(Mono.just(true));
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenReturn(Mono.empty());
    }

    // --- who --------------------------------------------------------------------------------------------------------

    private static Jwt jwt(String issuerRealm, String subject, String azp, String username) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer("http://keycloak.graal.test/realms/" + issuerRealm).subject(subject).claim("azp", azp)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300));
        if (username != null) {
            builder.claim("preferred_username", username);
        }
        return builder.build();
    }

    private static User user(String subject, String username) {
        User user = new User();
        user.setId("u-" + subject);
        user.setRemoteUserId(subject);
        user.setUsername(username);
        return user;
    }

    /** A human user of the realm of the tenant (console or CLI). */
    private InternalAuthentication human(String subject, String username) {
        return new InternalAuthentication("acme", AuthenticationType.USER, user(subject, username),
                jwt("acme-realm", subject, "graal-cli", username), null, false, null);
    }

    private <T> Mono<T> as(InternalAuthentication auth, Mono<T> call) {
        return call.contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth));
    }

    private static KeyPair ec(String curve) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    private static String pem(byte[] spki) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(spki)
                + "\n-----END PUBLIC KEY-----\n";
    }

    private static Throwable error(Mono<?> mono) {
        try {
            mono.block(Duration.ofSeconds(5));
        } catch (Throwable t) {
            return t;
        }
        throw new AssertionError("no error");
    }

    private static String code(Throwable t) {
        return t instanceof InternalException e ? e.getError().getCode() : t.getClass().getSimpleName();
    }

    @Test
    @DisplayName("machine tokens (agent, service account, client_credentials), platform administrator, other realm, locked account: 403 before anything, body never read")
    void machinesAndOutsidersAreRefused() throws Exception {
        String key = pem(ec("secp256r1").getPublic().getEncoded());
        User locked = user("sub-l", "lucie");
        locked.setLocked(true);
        List<InternalAuthentication> refused = List.of(
                new InternalAuthentication("acme", AuthenticationType.CLIENT, null, jwt("acme-realm", "service-account-graal-agent", "graal-agent", null), null, false, null),
                new InternalAuthentication("acme", AuthenticationType.CLIENT, user("sub-a", "alice"), jwt("acme-realm", "sub-a", "app-1", "alice"), null, false, null),
                new InternalAuthentication("acme", AuthenticationType.USER, user("sub-p", "root"), jwt("admin", "sub-p", "graal-ui", "root"), null, true, null),
                new InternalAuthentication("acme", AuthenticationType.USER, user("sub-a", "alice"), jwt("other-realm", "sub-a", "graal-ui", "alice"), null, false, null),
                new InternalAuthentication("other", AuthenticationType.USER, user("sub-a", "alice"), jwt("acme-realm", "sub-a", "graal-ui", "alice"), null, false, null),
                new InternalAuthentication("acme", AuthenticationType.USER, user("sub-x", "alice"), jwt("acme-realm", "sub-a", "graal-ui", "alice"), null, false, null),
                new InternalAuthentication("acme", AuthenticationType.USER, locked, jwt("acme-realm", "sub-l", "graal-ui", "lucie"), null, false, null));
        for (InternalAuthentication auth : refused) {
            AtomicBoolean read = new AtomicBoolean();
            Mono<Map<String, Object>> body = Mono.fromCallable(() -> {
                read.set(true);
                return Map.<String, Object>of("public_key", key);
            });
            assertThat(code(error(as(auth, this.manager.issueCertificate(this.tenant, body))))).as(auth.toString()).isEqualTo("UNAUTHORIZED");
            assertThat(code(error(as(auth, this.manager.clientConfig(this.tenant))))).isEqualTo("UNAUTHORIZED");
            assertThat(read).isFalse();
        }
        assertThat(code(error(this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))))).as("anonymous").isEqualTo("UNAUTHORIZED");
        Mockito.verify(this.repository, Mockito.never()).findKdc(any());
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    @Test
    @DisplayName("lot KG2c: me/* bounded by (tenant, sub) — beyond that, 429 KERBEROS_RATE_LIMITED before the KDC and the body; another user has their own count")
    void meIsRateLimited() throws Exception {
        ManagedKdcManager limited = new ManagedKdcManager(this.repository, this.scheduler, Mockito.mock(SecretManagerInputPort.class), this.rbac,
                Instant::now, "", null, null, null, "", new graal.systems.system.KdcRateLimits(2, 1, 1, 1));
        AtomicBoolean read = new AtomicBoolean();
        Mono<Map<String, Object>> body = Mono.fromCallable(() -> {
            read.set(true);
            return Map.of();
        });
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.empty());
        assertThat(code(error(as(human("sub-c", "carole"), limited.clientConfig(this.tenant))))).isEqualTo("KERBEROS_KDC_NOT_FOUND");
        assertThat(code(error(as(human("sub-c", "carole"), limited.issueCertificate(this.tenant, body))))).isEqualTo("KERBEROS_KDC_NOT_FOUND");
        Mockito.clearInvocations(this.repository);
        Throwable third = error(as(human("sub-c", "carole"), limited.issueCertificate(this.tenant, body)));
        assertThat(third).isInstanceOf(graal.systems.core.TooManyRequestsException.class);
        assertThat(code(third)).isEqualTo("KERBEROS_RATE_LIMITED");
        assertThat(((graal.systems.core.TooManyRequestsException) third).getRetryAfterSeconds()).isEqualTo(60);
        Mockito.verify(this.repository, Mockito.never()).findKdc(any());
        assertThat(read).isFalse();
        assertThat(code(error(as(human("sub-d", "denis"), limited.clientConfig(this.tenant))))).isEqualTo("KERBEROS_KDC_NOT_FOUND");
    }

    @Test
    @DisplayName("no KDC: 404; image absent: 501; sso_users false: 409 — in this order, the body never read")
    void refusalsBeforeTheBody() {
        AtomicBoolean read = new AtomicBoolean();
        Mono<Map<String, Object>> body = Mono.fromCallable(() -> {
            read.set(true);
            return Map.of();
        });
        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.empty());
        Throwable none = error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, body)));
        assertThat(none).isInstanceOf(NothingWrittenException.class);
        assertThat(code(none)).isEqualTo("KERBEROS_KDC_NOT_FOUND");

        Mockito.when(this.repository.findKdc("acme")).thenReturn(Mono.just(this.kdc));
        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        assertThat(error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, body)))).isInstanceOf(FeatureDisabledException.class);
        assertThat(error(as(human("sub-a", "alice"), this.manager.clientConfig(this.tenant)))).isInstanceOf(FeatureDisabledException.class);

        Mockito.when(this.scheduler.unavailable()).thenReturn(null);
        this.kdc.setSsoUsers(false);
        Throwable off = error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, body)));
        assertThat(off).isInstanceOf(ConflictException.class);
        assertThat(code(off)).isEqualTo("KERBEROS_SSO_USERS_DISABLED");
        assertThat(code(error(as(human("sub-a", "alice"), this.manager.clientConfig(this.tenant))))).isEqualTo("KERBEROS_SSO_USERS_DISABLED");
        assertThat(read).isFalse();
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    @Test
    @DisplayName("the SAN is the TOKEN's principal, even if the body names another principal, another realm or another sub")
    void theSanComesFromTheToken() throws Exception {
        // The KDC does not serve the new list yet: graal-api patches it, then it does.
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any())).thenReturn(Mono.just(false), Mono.just(true));
        KeyPair keys = ec("secp256r1");
        Map<String, Object> body = Map.of("public_key", pem(keys.getPublic().getEncoded()), "principal", "bob@" + REALM,
                "name", "bob", "realm", "OTHER.GRAAL", "sub", "sub-b", "user_subject", "sub-b");
        ManagedKdcManagerInputPort.UserCertificate issued = as(human("sub-a", "Alice.Dupont"), this.manager.issueCertificate(this.tenant, Mono.just(body)))
                .block(Duration.ofSeconds(5));
        assertThat(issued.principal()).isEqualTo("alice.dupont@" + REALM);
        X509Certificate cert = certificate(issued.certificatePem());
        assertThat(KdcPkinitTest.without(cert)).containsExactly("1:alice.dupont@" + REALM);
        assertThat(cert.getPublicKey()).isEqualTo(keys.getPublic());
        cert.verify(new KdcPkinit(ROOT).authority(REALM).getPublicKey());
        assertThat(Duration.between(Instant.now(), issued.notAfter())).isLessThanOrEqualTo(Duration.ofMinutes(5)).isGreaterThan(Duration.ofMinutes(4));

        ArgumentCaptor<ManagedKdcPrincipal> created = ArgumentCaptor.forClass(ManagedKdcPrincipal.class);
        Mockito.verify(this.repository).createPrincipal(created.capture());
        assertThat(created.getValue().getName()).isEqualTo("alice.dupont");
        assertThat(created.getValue().getKind()).isEqualTo(ManagedKdcPrincipal.USER);
        assertThat(created.getValue().getUserSubject()).isEqualTo("sub-a");
        assertThat(created.getValue().entry()).isEqualTo("alice.dupont:1:sso");
        Mockito.verify(this.scheduler).updatePrincipals(any(), any(), anyList());
    }

    @Test
    @DisplayName("name FROZEN to the sub: a changed preferred_username keeps the first name; a name taken by another sub (or a tombstone): 409")
    void theNameIsFrozenToTheSubject() throws Exception {
        String key = pem(ec("secp256r1").getPublic().getEncoded());
        ManagedKdcPrincipal frozen = new ManagedKdcPrincipal();
        frozen.setId("p-1");
        frozen.setName("alice");
        frozen.setKind(ManagedKdcPrincipal.USER);
        frozen.setUserSubject("sub-a");
        Mockito.when(this.repository.findUserPrincipalBySubject("acme", "kdc-1", "sub-a")).thenReturn(Mono.just(frozen));
        assertThat(as(human("sub-a", "alice.renamed"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key))))
                .block(Duration.ofSeconds(5)).principal()).isEqualTo("alice@" + REALM);
        assertThat(as(human("sub-a", "alice.renamed"), this.manager.clientConfig(this.tenant)).block(Duration.ofSeconds(5)).principal())
                .isEqualTo("alice@" + REALM);
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());

        // Another sub whose user name gives the same principal: never given, 409.
        Mockito.when(this.repository.findPrincipalByName("acme", "kdc-1", "alice")).thenReturn(Mono.just(frozen));
        Throwable taken = error(as(human("sub-z", "Alice"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))));
        assertThat(code(taken)).isEqualTo("KERBEROS_USER_NAME_TAKEN");
        assertThat(taken).isInstanceOf(ConflictException.class);

        // A concurrent insert of the same name by another sub (the row came first): 409 too, never the other's principal.
        Mockito.when(this.repository.findPrincipalByName("acme", "kdc-1", "zoe")).thenReturn(Mono.empty());
        Mockito.doReturn(Mono.empty()).when(this.repository).createPrincipal(any());
        assertThat(code(error(as(human("sub-y", "zoe"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))))))
                .isEqualTo("KERBEROS_USER_NAME_TAKEN");
    }

    @Test
    @DisplayName("revoked by the administrator: never restored by its user (409), never given to another sub")
    void aRevokedPrincipalStaysRevoked() throws Exception {
        String key = pem(ec("secp256r1").getPublic().getEncoded());
        ManagedKdcPrincipal retired = new ManagedKdcPrincipal();
        retired.setId("p-1");
        retired.setName("alice");
        retired.setKind(ManagedKdcPrincipal.USER);
        retired.setUserSubject("sub-a");
        retired.setRetired(true);
        Mockito.when(this.repository.findUserPrincipalBySubject("acme", "kdc-1", "sub-a")).thenReturn(Mono.just(retired));
        Throwable revoked = error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))));
        assertThat(code(revoked)).isEqualTo("KERBEROS_USER_REVOKED");
        assertThat(revoked).isInstanceOf(ConflictException.class);

        Mockito.when(this.repository.findPrincipalByName("acme", "kdc-1", "alice")).thenReturn(Mono.just(retired));
        assertThat(code(error(as(human("sub-b", "alice"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))))))
                .isEqualTo("KERBEROS_USER_NAME_TAKEN");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    @Test
    @DisplayName("name frozen within the TENANT: a recreated KDC gives everyone their name back; a name bound to another sub: 409")
    void theNameIsFrozenInTheTenant() throws Exception {
        String key = pem(ec("secp256r1").getPublic().getEncoded());
        Mockito.when(this.repository.findUserNameBySubject("acme", "sub-a")).thenReturn(Mono.just("alice.first"));
        assertThat(as(human("sub-a", "alice.renamed"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key))))
                .block(Duration.ofSeconds(5)).principal()).isEqualTo("alice.first@" + REALM);
        assertThat(as(human("sub-a", "alice.renamed"), this.manager.clientConfig(this.tenant)).block(Duration.ofSeconds(5)).principal())
                .isEqualTo("alice.first@" + REALM);

        // The name was bound to another sub under a former KDC: never given.
        Mockito.doReturn(Mono.just("sub-bob")).when(this.repository).bindUserName(eq("acme"), eq("bob"), eq("sub-z"), any());
        Mockito.clearInvocations(this.repository);
        assertThat(code(error(as(human("sub-z", "bob"), this.manager.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))))))
                .isEqualTo("KERBEROS_USER_NAME_TAKEN");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    @Test
    @DisplayName("cap: 500 users served, the 501st receives 409 KERBEROS_USER_LIMIT, nothing is created")
    void cap() throws Exception {
        Mockito.when(this.repository.countActiveUserPrincipals("acme", "kdc-1")).thenReturn(Mono.just(500L));
        Throwable full = error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant,
                Mono.just(Map.of("public_key", pem(ec("secp256r1").getPublic().getEncoded()))))));
        assertThat(code(full)).isEqualTo("KERBEROS_USER_LIMIT");
        assertThat(full.getMessage()).contains("500");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
        Mockito.when(this.repository.countActiveUserPrincipals("acme", "kdc-1")).thenReturn(Mono.just(499L));
        assertThat(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant,
                Mono.just(Map.of("public_key", pem(ec("secp256r1").getPublic().getEncoded()))))).block(Duration.ofSeconds(5))).isNotNull();
    }

    @Test
    @DisplayName("key: P-384, RSA, private key, certificate, arbitrary text, absent: explicit 400, nothing is created")
    void onlyP256() throws Exception {
        KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
        rsa.initialize(2048);
        Map<String, Object> missing = Map.of();
        List<Map<String, Object>> bodies = List.of(
                Map.of("public_key", pem(ec("secp384r1").getPublic().getEncoded())),
                Map.of("public_key", pem(rsa.generateKeyPair().getPublic().getEncoded())),
                Map.of("public_key", Base64.getEncoder().encodeToString(ec("secp521r1").getPublic().getEncoded())),
                Map.of("public_key", "-----BEGIN " + "PRIVATE" + " KEY-----\nAAAA\n-----END " + "PRIVATE" + " KEY-----"),
                Map.of("public_key", "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----"),
                Map.of("public_key", "not a key"),
                Map.of("public_key", "A".repeat(5000)),
                Map.of("public_key", 42));
        for (Map<String, Object> body : bodies) {
            assertThat(code(error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, Mono.just(body))))))
                    .as(String.valueOf(body).substring(0, Math.min(60, String.valueOf(body).length()))).isEqualTo("KERBEROS_PUBLIC_KEY_INVALID");
        }
        assertThat(code(error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant, Mono.just(missing)))))).isEqualTo("MISSING_PARAMETER");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
        // The DER in base64 of a P-256 SPKI is accepted, as its PEM.
        assertThat(KerberosUserSso.parsePublicKey(Base64.getEncoder().encodeToString(ec("secp256r1").getPublic().getEncoded()))).isNotNull();
    }

    @Test
    @DisplayName("a point off the P-256 curve is refused")
    void aPointOffTheCurveIsRefused() throws Exception {
        byte[] spki = ec("secp256r1").getPublic().getEncoded();
        spki[spki.length - 1] ^= 0x01;
        assertThatThrownBy(() -> KerberosUserSso.parsePublicKey(pem(spki))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("P-256");
    }

    @Test
    @DisplayName("the KDC does not serve the principal in time: 503 + Retry-After, no certificate")
    void notServedInTime() throws Exception {
        Mockito.when(this.scheduler.awaitPrincipals(any(), any(), anyList(), any())).thenReturn(Mono.just(false));
        Throwable late = error(as(human("sub-a", "alice"), this.manager.issueCertificate(this.tenant,
                Mono.just(Map.of("public_key", pem(ec("secp256r1").getPublic().getEncoded()))))));
        assertThat(late).isInstanceOf(ServiceUnavailableException.class);
        assertThat(code(late)).isEqualTo("KERBEROS_KDC_NOT_READY");
    }

    @Test
    @DisplayName("names: preferred_username normalized; impossible: explicit 400")
    void names() {
        assertThat(KerberosUserSso.normalise("Alice")).contains("alice");
        assertThat(KerberosUserSso.normalise("  Élodie.Müller ")).contains("elodie.muller");
        assertThat(KerberosUserSso.normalise("alice@acme.fr")).contains("alice-acme.fr");
        for (String refused : List.of("", "   ", "1alice", "-alice", "a".repeat(65), "krbtgt", "kadmin", "日本", "jean pierre",
                "a@b@c", "alice+x", "alice/admin")) {
            assertThat(KerberosUserSso.normalise(refused)).as(refused).isEmpty();
        }
        assertThat(KerberosUserSso.normalise(null)).isEmpty();
        assertThat(code(error(as(human("sub-a", "1234"), this.manager.clientConfig(this.tenant))))).isEqualTo("KERBEROS_USER_NAME_INVALID");
    }

    @Test
    @DisplayName("KG2e review: the console token (graal-ui, also that of the MCP connector) reads client-config but NEVER obtains a certificate; body never read")
    void onlyTheCliGetsACertificate() throws Exception {
        String key = pem(ec("secp256r1").getPublic().getEncoded());
        for (String azp : List.of("graal-ui", "GRAAL-CLI", "graal-cli-2")) {
            InternalAuthentication console = new InternalAuthentication("acme", AuthenticationType.USER, user("sub-a", "alice"),
                    jwt("acme-realm", "sub-a", azp, "alice"), null, false, null);
            AtomicBoolean read = new AtomicBoolean();
            Mono<Map<String, Object>> body = Mono.fromCallable(() -> {
                read.set(true);
                return Map.<String, Object>of("public_key", key);
            });
            assertThat(code(error(as(console, this.manager.issueCertificate(this.tenant, body))))).as(azp).isEqualTo("UNAUTHORIZED");
            assertThat(read).isFalse();
        }
        InternalAuthentication console = new InternalAuthentication("acme", AuthenticationType.USER, user("sub-a", "alice"),
                jwt("acme-realm", "sub-a", "graal-ui", "alice"), null, false, null);
        assertThat(as(console, this.manager.clientConfig(this.tenant)).block(Duration.ofSeconds(5)).principal()).isEqualTo("alice@" + REALM);
        ManagedKdcManager noCli = this.manager;
        noCli.setCliClientId("");
        assertThat(code(error(as(human("sub-a", "alice"), noCli.issueCertificate(this.tenant, Mono.just(Map.of("public_key", key)))))))
                .as("no CLI configured: nobody").isEqualTo("UNAUTHORIZED");
        noCli.setCliClientId("graal-cli");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    @Test
    @DisplayName("client-config: realm, internal KDC, KdcPkinit authority, krb5.conf AES/TCP/without DNS with pkinit_anchors, principal; no proxy_url")
    void clientConfig() {
        ManagedKdcManagerInputPort.ClientConfig config = as(human("sub-a", "alice"), this.manager.clientConfig(this.tenant)).block(Duration.ofSeconds(5));
        assertThat(config.realm()).isEqualTo(REALM);
        assertThat(config.kdc()).isEqualTo("kdc-x.ns.svc.cluster.local:88");
        assertThat(config.proxyUrl()).isNull();
        assertThat(config.caPem()).isEqualTo(new KdcPkinit(ROOT).authorityPem(REALM));
        assertThat(config.principal()).isEqualTo("alice@" + REALM);
        assertThat(config.krb5Conf())
                .contains("default_realm = " + REALM)
                .contains("kdc = kdc-x.ns.svc.cluster.local:88\n")
                .contains("pkinit_anchors = FILE:" + KerberosUserSso.ANCHORS_PLACEHOLDER)
                .contains("dns_lookup_kdc = false").contains("dns_lookup_realm = false").contains("udp_preference_limit = 1")
                .contains("permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96")
                .doesNotContain("rc4").doesNotContain("des");
        Mockito.verify(this.repository, Mockito.never()).createPrincipal(any());
    }

    // --- PATCH /kerberos/kdc ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("PATCH: permission before the body; sso_users only; the row then the Deployment; a refused patch restores the row")
    @SuppressWarnings("unchecked")
    void update() {
        AtomicBoolean read = new AtomicBoolean();
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class)))
                .thenReturn(Mono.error(new InternalException(graal.systems.system.StandardErrorCodes.UNAUTHORIZED.getError())));
        assertThat(code(error(this.manager.updateKdc(this.tenant, Mono.fromCallable(() -> {
            read.set(true);
            return Map.of("sso_users", true);
        }))))).isEqualTo("UNAUTHORIZED");
        assertThat(read).isFalse();
        Mockito.when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));

        this.kdc.setSsoUsers(false);
        assertThat(code(error(this.manager.updateKdc(this.tenant, Mono.just(Map.of("realm", "X")))))).isEqualTo("KERBEROS_KDC_INVALID");
        assertThat(code(error(this.manager.updateKdc(this.tenant, Mono.just(Map.of("sso_users", "yes")))))).isEqualTo("KERBEROS_KDC_INVALID");
        assertThat(code(error(this.manager.updateKdc(this.tenant, Mono.just(Map.of()))))).isEqualTo("MISSING_PARAMETER");
        Mockito.verify(this.repository, Mockito.never()).setSsoUsers(any(), any(), anyBoolean(), any());

        Mockito.when(this.repository.setSsoUsers(any(), any(), anyBoolean(), any())).thenReturn(Mono.empty());
        ManagedKdc updated = this.manager.updateKdc(this.tenant, Mono.just(Map.of("sso_users", true))).block(Duration.ofSeconds(5));
        assertThat(updated.isSsoUsers()).isTrue();
        org.mockito.InOrder order = Mockito.inOrder(this.repository, this.scheduler);
        order.verify(this.repository).setSsoUsers(eq("acme"), eq("kdc-1"), eq(true), any());
        order.verify(this.scheduler).updatePrincipals(any(), Mockito.argThat(ManagedKdc::isSsoUsers), anyList());

        // Same value: nothing written, nothing patched.
        Mockito.clearInvocations(this.repository, this.scheduler);
        this.manager.updateKdc(this.tenant, Mono.just(Map.of("sso_users", true))).block(Duration.ofSeconds(5));
        Mockito.verify(this.repository, Mockito.never()).setSsoUsers(any(), any(), anyBoolean(), any());
        Mockito.verify(this.scheduler, Mockito.never()).updatePrincipals(any(), any(), anyList());

        // The cluster refuses the patch: the row goes back to true.
        Mockito.when(this.scheduler.updatePrincipals(any(), any(), anyList())).thenReturn(Mono.error(new IllegalStateException("422")));
        assertThat(error(this.manager.updateKdc(this.tenant, Mono.just(Map.of("sso_users", false))))).hasMessage("422");
        Mockito.verify(this.repository).setSsoUsers(eq("acme"), eq("kdc-1"), eq(false), any());
        Mockito.verify(this.repository).setSsoUsers(eq("acme"), eq("kdc-1"), eq(true), any());
        assertThat(this.kdc.isSsoUsers()).isTrue();

        Mockito.when(this.scheduler.unavailable()).thenReturn("graal.kerberos.kdc.image is empty");
        assertThat(error(this.manager.updateKdc(this.tenant, Mono.just(Map.of("sso_users", false))))).isInstanceOf(FeatureDisabledException.class);
    }

    private static X509Certificate certificate(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }
}
