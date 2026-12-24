package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Blob;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Metadata;
import graal.systems.core.SignatureAuthenticationToken;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.CryptoUtils;
import graal.systems.system.Device;
import graal.systems.system.Enrollment;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.system.adapter.SearchOperationAdapter;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuples;

import java.io.ByteArrayOutputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The complete path of a device (ADR 0027), without database or network: an enrollment issued by
 * {@link EnrollmentManager}, its certificate posted by the device in a PKCS#12, the device created
 * by {@link DeviceManager}, then its signed {@code PATCH}.
 */
class DeviceEnrollmentTest {

    static final Instant NOW = Instant.parse("2026-09-30T12:00:00Z");
    /** What the anonymous caller of POST /devices sees, whatever the reason (item 5). */
    static final String OPAQUE = "ENROLLMENT_REFUSED Enrollment refused";

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private final Map<String, Enrollment> enrollments = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    /** The tenant of each row: the mocked repositories filter by tenant, like the SQL. */
    private final Map<String, String> owners = new HashMap<>();
    private Tenant another;
    private Tenant tenant;
    private EnrollmentManager enrollmentManager;
    private DeviceManager deviceManager;
    private RbacService rbac;

    @BeforeAll
    static void provider() {
        // The REAL BouncyCastle under the name "BC". A test that ran Liquibase before this one had all the
        // JDBC drivers loaded, including Snowflake, which registers its shaded copy of BouncyCastle:
        // without this replacement, this test read the PKCS#12s with it — which ignores DeviceManager's
        // iteration cap (red depending on test order, measured on 2026-10-02).
        if (!(Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) instanceof BouncyCastleProvider)) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant = new Tenant();
        this.tenant.setId("graal-admin");
        this.tenant.setName("Admin tenant");
        this.tenant.setMetadata(new Metadata());

        EnrollmentRepositoryAdapter enrollmentRepository = Mockito.mock(EnrollmentRepositoryAdapter.class);
        when(enrollmentRepository.createEnrollment(any(), any())).thenAnswer(i -> {
            Enrollment e = i.getArgument(1);
            this.enrollments.put(e.getId(), e);
            this.owners.put(e.getId(), i.<Tenant>getArgument(0).getId());
            return Mono.just(e);
        });
        when(enrollmentRepository.findEnrollmentById(any(), anyString()))
                .thenAnswer(i -> Mono.justOrEmpty(this.enrollments.get(i.<String>getArgument(1)))
                        .filter(e -> i.<Tenant>getArgument(0).getId().equals(this.owners.get(e.getId()))));
        when(enrollmentRepository.consumeEnrollment(any(), anyString()))
                .thenAnswer(i -> Mono.just(this.enrollments.remove(i.<String>getArgument(1)) != null));
        when(enrollmentRepository.deleteEnrollment(any(), any())).thenAnswer(i -> {
            this.enrollments.remove(i.<Enrollment>getArgument(1).getId());
            return Mono.empty();
        });
        DeviceRepositoryAdapter deviceRepository = Mockito.mock(DeviceRepositoryAdapter.class);
        when(deviceRepository.createDevice(any(), any())).thenAnswer(i -> {
            Device d = i.getArgument(1);
            this.devices.put(d.getId(), d);
            this.owners.put(d.getId(), i.<Tenant>getArgument(0).getId());
            return Mono.just(d);
        });
        when(deviceRepository.updateDevice(any(), any())).thenAnswer(i -> {
            Device d = i.getArgument(1);
            this.devices.put(d.getId(), d);
            return Mono.just(d);
        });
        when(deviceRepository.findDeviceById(any(), anyString()))
                .thenAnswer(i -> Mono.justOrEmpty(this.devices.get(i.<String>getArgument(1)))
                        .filter(d -> i.<Tenant>getArgument(0).getId().equals(this.owners.get(d.getId()))));
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        when(quotas.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(true, 10, 0, 1)));
        when(quotas.incrementOrDecrementValueForQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(1));
        TenantManagerInputPort tenants = Mockito.mock(TenantManagerInputPort.class);
        this.another = new Tenant();
        this.another.setId("other");
        this.another.setName("Other tenant");
        this.another.setMetadata(new Metadata());
        when(tenants.findTenantById(anyString())).thenAnswer(i -> switch (i.<String>getArgument(0)) {
            case "graal-admin" -> Mono.just(this.tenant);
            case "other" -> Mono.just(this.another);
            default -> Mono.empty();
        });
        SearchOperationAdapter search = Mockito.mock(SearchOperationAdapter.class);
        when(search.save(any(Tenant.class), any())).thenReturn(Mono.empty());
        this.rbac = Mockito.mock(RbacService.class);
        when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenAnswer(i -> i.getArgument(4));
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));

        this.enrollmentManager = new EnrollmentManager(enrollmentRepository, this.clock::get, quotas, this.rbac);
        this.enrollmentManager.setDevicesApiEndpoint("https://api.graal.example");
        this.deviceManager = new DeviceManager(deviceRepository, enrollmentRepository, search, this.clock::get, quotas, tenants, this.rbac,
                new DeviceRequestVerifier(this.clock::get, Duration.ofMinutes(5), DeviceRequestVerifierTest.memoryNonces()),
                new DeviceApiserverPolicy("10.75.0.0/24", "10.42.0.0/16,10.43.0.0/16"));
    }

    @Test
    @DisplayName("POST /enrollments without /tenant/admin (MCP agent, plain member): refused, no certificate issued")
    @SuppressWarnings("unchecked")
    void enrollmentRequiresTenantAdmin() {
        when(this.rbac.doIfPermission(any(Tenant.class), eq(CommonActions.TENANT), eq("graal-admin"), eq(CommonActions.TENANT_ADMIN), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        Enrollment enrollment = new Enrollment();
        enrollment.setDescription("tentative");
        assertThatThrownBy(() -> this.enrollmentManager.createEnrollment(this.tenant, enrollment).block())
                .satisfies(e -> assertThat(refusal(e)).contains("UNAUTHORIZED"));
        assertThat(this.enrollments).as("no enrollment written").isEmpty();
        assertThat(enrollment.getDeviceCertificate()).as("no certificate issued").isNull();
    }

    private Enrollment enroll() {
        Enrollment enrollment = new Enrollment();
        enrollment.setDescription("appliance atelier 3");
        return this.enrollmentManager.createEnrollment(this.tenant, enrollment).block();
    }

    /** What the agent does: the enrollment's certificate, alone, in a PKCS#12 with an empty password. */
    static byte[] pkcs12(X509Certificate certificate) throws Exception {
        KeyStore store = KeyStore.getInstance(CryptoUtils.PKCS_12, CryptoUtils.PLATFORM_PKCS12_PROVIDER);
        store.load(null, null);
        store.setCertificateEntry(CryptoUtils.CERTIFICATE_NAME, certificate);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        store.store(out, null);
        return out.toByteArray();
    }

    static Flux<Blob> part(byte[] content) {
        ByteBufferBlob blob = new ByteBufferBlob();
        blob.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(content)));
        return Flux.just(blob);
    }

    private static String refusal(Throwable e) {
        assertThat(e).isInstanceOf(InternalException.class);
        return ((InternalException) e).getError().getCode() + " " + ((InternalException) e).getError().getMessage();
    }

    @Test
    @DisplayName("POST /enrollments: the issued certificate carries tenant, enrollment, API URL and an expiry; CN <= 64")
    void enrollmentCertificate() {
        Enrollment enrollment = enroll();
        X509Certificate certificate = enrollment.getDeviceCertificate();
        assertThat(DeviceManager.extension(certificate, CryptoUtils.TENANT_ID_IDENTIFIER)).isEqualTo("graal-admin");
        assertThat(DeviceManager.extension(certificate, CryptoUtils.ENROLLMENT_ID_IDENTIFIER)).isEqualTo(enrollment.getId());
        assertThat(DeviceManager.extension(certificate, CryptoUtils.ENDPOINT_URL_IDENTIFIER)).isEqualTo("https://api.graal.example");
        assertThat(certificate.getNotAfter().toInstant()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(certificate.getSubjectX500Principal().getName()).contains("CN=graal enrollment " + enrollment.getId());
    }

    @Test
    @DisplayName("with no configured URL or tenant metadata (graal-admin): the 2.5.4.87 extension is omitted, no 500")
    void enrollmentWithoutEndpoint() {
        this.enrollmentManager.setDevicesApiEndpoint("");
        Enrollment enrollment = enroll();
        assertThat(DeviceManager.extension(enrollment.getDeviceCertificate(), CryptoUtils.ENDPOINT_URL_IDENTIFIER)).isNull();
        this.tenant.getMetadata().any().put("api-endpoint", "https://metadonnee.example");
        assertThat(DeviceManager.extension(enroll().getDeviceCertificate(), CryptoUtils.ENDPOINT_URL_IDENTIFIER)).isEqualTo("https://metadonnee.example");
    }

    @Test
    @DisplayName("POST /devices: the enrollment certificate creates the device, returns its private key, and works only ONCE")
    void enrollOnce() throws Exception {
        Enrollment enrollment = enroll();
        byte[] p12 = pkcs12(enrollment.getDeviceCertificate());

        Device device = this.deviceManager.createDevice(part(p12)).block();
        assertThat(device).isNotNull();
        assertThat(device.getPrivateKey()).isNotNull();
        assertThat(device.getPublicKey()).isNotNull();
        assertThat(device.getName()).isEqualTo("appliance atelier 3");
        assertThat(this.enrollments).as("the enrollment is consumed").isEmpty();

        assertThatThrownBy(() -> this.deviceManager.createDevice(part(p12)).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
    }

    @Test
    @DisplayName("POST /devices: forged certificate (right extensions, other key), expired enrollment, unreadable PKCS#12 → 400 ENROLLMENT_REFUSED")
    void refusals() throws Exception {
        Enrollment genuine = enroll();
        // A fake: good extensions, but issued for ANOTHER enrollment (another root key).
        Enrollment other = enroll();
        assertThat(this.deviceManager.enrollmentViolation(this.enrollments.get(genuine.getId()), other.getDeviceCertificate(), NOW))
                .hasValueSatisfying(r -> assertThat(r).contains("not issued for this enrollment"));

        this.clock.set(NOW.plus(Duration.ofDays(8)));
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(genuine.getDeviceCertificate()))).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        this.clock.set(NOW);

        assertThatThrownBy(() -> this.deviceManager.createDevice(part("not a pkcs12".getBytes())).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate("not a pkcs12".getBytes()))
                .satisfies(e -> assertThat(refusal(e)).contains("PKCS#12"));
        assertThatThrownBy(() -> this.deviceManager.createDevice(Flux.empty()).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
    }

    private Device enrolledDevice() throws Exception {
        return this.deviceManager.createDevice(part(pkcs12(enroll().getDeviceCertificate()))).block();
    }

    private static Device copy(Device d) {
        Device c = new Device();
        c.setId(d.getId());
        c.setName(d.getName());
        c.setPublicKey(d.getPublicKey());
        c.setCreated(d.getCreated());
        c.setTarget(d.getTarget());
        c.setTrusted(d.isTrusted());
        return c;
    }

    private static KubernetesTarget kubeconfigTarget(String yaml) {
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(yaml.getBytes()));
        return target;
    }

    static final String KUBECONFIG = """
            apiVersion: v1
            kind: Config
            clusters: [{name: device, cluster: {server: "https://10.75.0.2:6443", certificate-authority-data: Zm9v}}]
            users: [{name: graal, user: {token: test-token}}]
            contexts: [{name: device, context: {cluster: device, user: graal, namespace: graal-run}}]
            current-context: device
            """;

    @Test
    @DisplayName("PATCH signed by the device: sets its kubeconfig; a patched /id does not overwrite ANOTHER device")
    void signedPatchSetsKubeconfigAndCannotRetargetAnotherDevice() throws Exception {
        Device device = enrolledDevice();
        PrivateKey privateKey = device.getPrivateKey();
        device.setPrivateKey(null);
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), privateKey);

        Device patched = copy(device);
        patched.setId("another-device");
        patched.setTarget(kubeconfigTarget(KUBECONFIG));
        SignatureAuthenticationToken token = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-patch-000000000001", DeviceRequestVerifierTest.BODY_SHA);

        Device saved = this.deviceManager.updateDevice(this.tenant, device, patched)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(token)).block();
        assertThat(saved.getId()).isEqualTo(device.getId());
        assertThat(saved.getPublicKey()).isEqualTo(device.getPublicKey());
        assertThat(this.devices).doesNotContainKey("another-device");
        assertThat(((KubernetesTarget) this.devices.get(device.getId()).getTarget()).getKubeconfig()).startsWith("base64:");

        // Replayed as is: refused.
        SignatureAuthenticationToken replay = new SignatureAuthenticationToken(token.getSignature(), token.getMethod(), token.getPath(),
                token.getTenant(), token.getDate(), token.getNonce(), token.getContentSha256());
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, copy(device))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(replay)).block())
                .satisfies(e -> assertThat(refusal(e)).contains("INVALID_SIGNATURE").contains("replayed"));
    }

    @Test
    @DisplayName("target of a device: kubeconfig only — neither in-cluster nor exec-plugin; a non-admin human does not change it (403)")
    void deviceTargetRules() throws Exception {
        KubernetesTarget inCluster = new KubernetesTarget();
        inCluster.setMode("in-cluster");
        assertThat(this.deviceManager.targetViolation(null, inCluster)).hasValueSatisfying(r -> assertThat(r).contains("kubeconfig"));
        assertThat(this.deviceManager.targetViolation(null, kubeconfigTarget("users: [{name: x, user: {exec: {command: id}}}]")))
                .hasValueSatisfying(r -> assertThat(r).contains("exec"));
        assertThat(this.deviceManager.targetViolation(null, kubeconfigTarget(KUBECONFIG))).isEmpty();

        Device device = enrolledDevice();
        Device patched = copy(device);
        patched.setTarget(kubeconfigTarget(KUBECONFIG));
        // Without a signature (a user with DEVICE_EDIT, not platform administrator).
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, patched).block())
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining(DeviceManager.KUBECONFIG_PLATFORM_ADMIN_ONLY);
        // A name change, for its part, passes under DEVICE_EDIT.
        Device renamed = copy(device);
        renamed.setName("new name");
        assertThat(this.deviceManager.updateDevice(this.tenant, device, renamed).block().getName()).isEqualTo("new name");
    }

    @Test
    @DisplayName("a run does not go to a device without a kubeconfig (400 DEVICE_NOT_READY) or an unknown one (DEVICE_NOT_FOUND)")
    void runNeedsADeviceWithATarget() throws Exception {
        Device device = enrolledDevice();
        DeviceApiserverPolicy opened = new DeviceApiserverPolicy("10.75.0.0/24", "10.42.0.0/16");
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), opened).block())
                .satisfies(e -> assertThat(refusal(e)).contains("DEVICE_NOT_READY"));
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.empty(), "unknown", opened).block())
                .satisfies(e -> assertThat(refusal(e)).contains("DEVICE_NOT_FOUND"));
        device.setTarget(kubeconfigTarget(KUBECONFIG));
        // Review N4: without a policy, the run is refused (never again "no policy = no check").
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), null).block())
                .satisfies(e -> assertThat(refusal(e)).contains("INVALID_DEVICE_TARGET").contains("no device apiserver policy"));
        assertThat(JobManager.deviceReadyForRun(Mono.just(device), device.getId(), opened).block()).isSameAs(device);
        // The allowlist is read again AT LAUNCH: emptied since the write, the run is refused.
        DeviceApiserverPolicy closedPolicy = new DeviceApiserverPolicy("", "10.42.0.0/16");
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), closedPolicy).block())
                .satisfies(e -> assertThat(refusal(e)).contains("INVALID_DEVICE_TARGET").contains("allowed-apiserver-cidrs"));
        assertThat(JobManager.deviceReadyForRun(Mono.just(device), device.getId(),
                new DeviceApiserverPolicy("10.75.0.0/24", "10.42.0.0/16")).block()).isSameAs(device);
    }

    private static graal.systems.system.Job job(String identityId, graal.systems.system.Options options, graal.systems.system.Library... libraries) {
        graal.systems.system.Job job = new graal.systems.system.Job();
        job.setId("job-1");
        job.setIdentityId(identityId);
        job.setOptions(options);
        job.setLibraries(new java.util.ArrayList<>(java.util.List.of(libraries)));
        return job;
    }

    @Test
    @DisplayName("ADR 0025 'external cluster': identity only to a trusted device; RGW keys (file, low-code) never to a device")
    void whatARunMayCarryToADevice() {
        Device device = new Device();
        device.setId("d1");
        graal.systems.system.FileLibrary file = new graal.systems.system.FileLibrary();
        file.setKey("k");

        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.BashOptions()))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job("ident", new graal.systems.system.BashOptions())))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_NOT_TRUSTED"));
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.BashOptions(), file)))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_S3_UNSUPPORTED"));
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.LowCodeOptions())))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_S3_UNSUPPORTED"));

        // Control review, item 3: warehouse password (migration) and registry credentials.
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DatabaseMigrationOptions())))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_NOT_TRUSTED"));
        graal.systems.system.DockerOptions withRegistry = new graal.systems.system.DockerOptions();
        withRegistry.setCredentials("secret-registry");
        assertThat(JobManager.deviceRunViolation(device, job(null, withRegistry)))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_NOT_TRUSTED"));
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DockerOptions()))).isEmpty();

        device.setTrusted(true);
        assertThat(JobManager.deviceRunViolation(device, job("ident", new graal.systems.system.BashOptions()))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DatabaseMigrationOptions()))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job(null, withRegistry))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job("ident", new graal.systems.system.BashOptions(), file)))
                .as("even when trusted, a device does not receive the tenant's RGW keys")
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_S3_UNSUPPORTED"));
    }

    @Test
    @DisplayName("trusted: an enrolled device starts untrusted; neither it (signature) nor a non-admin declares itself trusted; the platform admin does")
    void onlyThePlatformAdminTrustsADevice() throws Exception {
        Device device = enrolledDevice();
        assertThat(device.isTrusted()).isFalse();
        PrivateKey privateKey = device.getPrivateKey();
        device.setPrivateKey(null);
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), privateKey);

        Device selfTrusted = copy(device);
        selfTrusted.setTrusted(true);
        SignatureAuthenticationToken token = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-trust-00000000001", DeviceRequestVerifierTest.BODY_SHA);
        assertThat(this.deviceManager.updateDevice(this.tenant, device, selfTrusted)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(token)).block().isTrusted()).isFalse();

        Device byMember = copy(device);
        byMember.setTrusted(true);
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, byMember).block())
                .isInstanceOf(ResponseStatusException.class);

        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        Device byAdmin = copy(device);
        byAdmin.setTrusted(true);
        assertThat(this.deviceManager.updateDevice(this.tenant, device, byAdmin).block().isTrusted()).isTrue();
    }

    /** A "legacy" PKCS#12 (3DES, like `openssl -legacy`) with the chosen number of iterations, empty password. */
    static byte[] legacyPkcs12(X509Certificate certificate, int iterations) throws Exception {
        org.bouncycastle.pkcs.jcajce.JcaPKCS12SafeBagBuilder bag = new org.bouncycastle.pkcs.jcajce.JcaPKCS12SafeBagBuilder(certificate);
        bag.addBagAttribute(org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers.pkcs_9_at_friendlyName,
                new org.bouncycastle.asn1.DERBMPString(CryptoUtils.CERTIFICATE_NAME));
        org.bouncycastle.pkcs.PKCS12PfxPduBuilder pfx = new org.bouncycastle.pkcs.PKCS12PfxPduBuilder();
        pfx.addEncryptedData(new org.bouncycastle.pkcs.jcajce.JcePKCSPBEOutputEncryptorBuilder(
                        org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers.pbeWithSHAAnd3_KeyTripleDES_CBC)
                        .setProvider(CryptoUtils.BC_PROVIDER).setIterationCount(iterations).build(new char[0]),
                new org.bouncycastle.pkcs.PKCS12SafeBag[]{bag.build()});
        return pfx.build(new org.bouncycastle.pkcs.jcajce.JcePKCS12MacCalculatorBuilder().setIterationCount(iterations), new char[0])
                .getEncoded(org.bouncycastle.asn1.ASN1Encoding.DER);
    }

    @Test
    @DisplayName("public route: a PKCS#12 with 200,000 iterations is refused (BouncyCastle cap); the same one with 2,048 passes")
    void pkcs12IterationCountIsBounded() throws Exception {
        assertThat(System.getProperty(DeviceManager.PKCS12_MAX_ITERATIONS_PROPERTY)).isEqualTo(DeviceManager.PKCS12_MAX_ITERATIONS);
        X509Certificate certificate = enroll().getDeviceCertificate();
        assertThat(DeviceManager.readEnrollmentCertificate(legacyPkcs12(certificate, 2048))).isEqualTo(certificate);
        byte[] heavyKeystore = legacyPkcs12(certificate, 200_000);
        assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate(heavyKeystore))
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
    }

    @Test
    @DisplayName("public route: the enrollment signature is verified BEFORE the quota (a forgery learns nothing about the quota)")
    void signatureBeforeQuota() throws Exception {
        Enrollment genuine = enroll();
        Enrollment other = enroll();
        // The certificate of "other" presented against the enrollment of "genuine": signature refusal.
        this.enrollments.get(genuine.getId()).setPlatformPublicKey(other.getPlatformPublicKey());
        this.enrollments.remove(other.getId());
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        when(quotas.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(false, 0, 0, 1)));
        org.springframework.test.util.ReflectionTestUtils.setField(this.deviceManager, "quotaManagerInputPort", quotas);

        // Real certificate of genuine, enrollment public key replaced: wrong signature.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(genuine.getDeviceCertificate()))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED").doesNotContain("QUOTA"));
        Mockito.verifyNoInteractions(quotas);
    }

    /** A REAL self-signed certificate (not an enrollment) carrying the chosen extensions. */
    static X509Certificate selfSigned(String tenantId, String enrollmentId) throws Exception {
        java.security.KeyPair keys = CryptoUtils.getKeyPairGenerator(new java.security.SecureRandom()).generateKeyPair();
        org.bouncycastle.asn1.x500.X500Name name = new org.bouncycastle.asn1.x500.X500Name("O=GraalSystems,CN=forge");
        org.bouncycastle.cert.X509v3CertificateBuilder builder = new org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder(name,
                java.math.BigInteger.TEN, java.util.Date.from(NOW.minusSeconds(60)), java.util.Date.from(NOW.plusSeconds(3600)), name, keys.getPublic());
        builder.addExtension(new org.bouncycastle.asn1.ASN1ObjectIdentifier(CryptoUtils.TENANT_ID_IDENTIFIER), false, new org.bouncycastle.asn1.DERUTF8String(tenantId));
        builder.addExtension(new org.bouncycastle.asn1.ASN1ObjectIdentifier(CryptoUtils.ENROLLMENT_ID_IDENTIFIER), false, new org.bouncycastle.asn1.DERUTF8String(enrollmentId));
        return new org.bouncycastle.cert.jcajce.JcaX509CertificateConverter().setProvider(CryptoUtils.BC_PROVIDER)
                .getCertificate(builder.build(new org.bouncycastle.operator.jcajce.JcaContentSignerBuilder(CryptoUtils.SIGNATURE_ALGORITHM)
                        .setProvider(CryptoUtils.BC_PROVIDER).build(keys.getPrivate())));
    }

    @Test
    @DisplayName("review point 14: SELF-SIGNED certificate with arbitrary extensions (right tenant, real enrollment) → refused, enrollment intact")
    void selfSignedCertificateWithArbitraryExtensions() throws Exception {
        Enrollment genuine = enroll();
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("graal-admin", genuine.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        assertThat(this.enrollments).as("a forgery does not consume the enrollment").containsKey(genuine.getId());
        assertThat(this.devices).isEmpty();
    }

    @Test
    @DisplayName("review point 14: wrong tenant — B's enrollment presented in A's name, or a certificate that claims B: refused")
    void wrongTenant() throws Exception {
        Enrollment deB = this.enrollmentManager.createEnrollment(this.another, new Enrollment()).block();
        // A certificate that announces tenant A with B's enrollment: not found at A.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("graal-admin", deB.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        // A certificate that announces B and its enrollment, but does not come from it: signature refused.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("other", deB.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        assertThat(this.devices).isEmpty();

        // A device of A, a request duly signed by it but presented under X-Tenant B: it does not exist at B.
        Device device = enrolledDevice();
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), device.getPrivateKey());
        SignatureAuthenticationToken underB = DeviceRequestVerifierTest.signed(keys, "GET", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-tenant-0000000001", SignatureAuthenticationToken.EMPTY_BODY_SHA256);
        assertThat(this.deviceManager.findDeviceById(this.another, device.getId())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(underB)).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("review point 6: enrollment consumed by a concurrent request between the read and the creation → refused, no device")
    void concurrentConsumption() throws Exception {
        Enrollment enrollment = enroll();
        byte[] p12 = pkcs12(enrollment.getDeviceCertificate());
        EnrollmentRepositoryAdapter repository = (EnrollmentRepositoryAdapter) org.springframework.test.util.ReflectionTestUtils
                .getField(this.deviceManager, "enrollmentRepositoryAdapter");
        // The other request won: the read still sees the enrollment, the deletion returns nothing.
        when(repository.consumeEnrollment(any(), eq(enrollment.getId()))).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(p12)).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        assertThat(this.devices).isEmpty();
    }

    static final String KUBECONFIG_OTHER_TOKEN = KUBECONFIG.replace("test-token", "token-renouvele");
    static final String KUBECONFIG_OTHER_CLUSTER = KUBECONFIG.replace("10.75.0.2", "10.75.0.9");

    @Test
    @DisplayName("N3 review: a trusted device that designates ANOTHER cluster through a signed PATCH loses its trust; a token renewal keeps it")
    void trustFollowsTheCluster() throws Exception {
        Device device = enrolledDevice();
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), device.getPrivateKey());
        device.setPrivateKey(null);
        device.setTarget(kubeconfigTarget(KUBECONFIG));
        device.setTrusted(true);
        this.devices.put(device.getId(), device);

        Device renewed = copy(device);
        renewed.setTarget(kubeconfigTarget(KUBECONFIG_OTHER_TOKEN));
        SignatureAuthenticationToken t1 = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-n3-0000000000001", DeviceRequestVerifierTest.BODY_SHA);
        Device after1 = this.deviceManager.updateDevice(this.tenant, device, renewed)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(t1)).block();
        assertThat(after1.isTrusted()).as("same cluster, renewed token: trust remains").isTrue();

        Device elsewhere = copy(after1);
        elsewhere.setTarget(kubeconfigTarget(KUBECONFIG_OTHER_CLUSTER));
        SignatureAuthenticationToken t2 = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-n3-0000000000002", DeviceRequestVerifierTest.BODY_SHA);
        Device after2 = this.deviceManager.updateDevice(this.tenant, after1, elsewhere)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(t2)).block();
        assertThat(after2.isTrusted()).as("other cluster: trust is dropped").isFalse();
    }

    @Test
    @DisplayName("N5 review: a human WITHOUT DEVICE_EDIT is refused by RBAC before any target check")
    @SuppressWarnings("unchecked")
    void rbacBeforeTargetCheck() throws Exception {
        Device device = enrolledDevice();
        when(this.rbac.doIfPermission(any(Tenant.class), eq(CommonActions.DEVICE), eq(device.getId()), eq(CommonActions.DEVICE_EDIT), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        Device patched = copy(device);
        // An invalid target: without RBAC first, the caller would learn why it is.
        patched.setTarget(kubeconfigTarget("users: [{name: x, user: {exec: {command: id}}}]"));
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, patched).block())
                .satisfies(e -> assertThat(refusal(e)).contains("UNAUTHORIZED").doesNotContain("exec"));
    }
}
