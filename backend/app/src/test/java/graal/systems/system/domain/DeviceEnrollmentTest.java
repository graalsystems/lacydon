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
 * Le chemin complet d'un appareil (ADR 0027), sans base ni réseau : un enrôlement émis par
 * {@link EnrollmentManager}, son certificat posté par l'appareil dans un PKCS#12, l'appareil créé
 * par {@link DeviceManager}, puis son {@code PATCH} signé.
 */
class DeviceEnrollmentTest {

    static final Instant NOW = Instant.parse("2026-09-30T12:00:00Z");
    /** Ce que voit l'appelant anonyme de POST /devices, quelle que soit la raison (point 5). */
    static final String OPAQUE = "ENROLLMENT_REFUSED Enrollment refused";

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    private final Map<String, Enrollment> enrollments = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    /** Le locataire de chaque ligne : les dépôts simulés filtrent par locataire, comme le SQL. */
    private final Map<String, String> owners = new HashMap<>();
    private Tenant autre;
    private Tenant tenant;
    private EnrollmentManager enrollmentManager;
    private DeviceManager deviceManager;
    private RbacService rbac;

    @BeforeAll
    static void provider() {
        // Le VRAI BouncyCastle sous le nom « BC ». Un test qui a joué Liquibase avant celui-ci a fait
        // charger tous les pilotes JDBC, dont Snowflake, qui inscrit sa copie ombrée de BouncyCastle :
        // sans ce remplacement, ce test lisait les PKCS#12 avec elle — qui ignore le plafond
        // d'itérations de DeviceManager (rouge selon l'ordre des tests, mesuré le 2026-10-02).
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
        this.autre = new Tenant();
        this.autre.setId("autre");
        this.autre.setName("Autre locataire");
        this.autre.setMetadata(new Metadata());
        when(tenants.findTenantById(anyString())).thenAnswer(i -> switch (i.<String>getArgument(0)) {
            case "graal-admin" -> Mono.just(this.tenant);
            case "autre" -> Mono.just(this.autre);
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
    @DisplayName("POST /enrollments sans /tenant/admin (agent MCP, simple membre) : refusé, aucun certificat émis")
    @SuppressWarnings("unchecked")
    void enrollmentRequiresTenantAdmin() {
        when(this.rbac.doIfPermission(any(Tenant.class), eq(CommonActions.TENANT), eq("graal-admin"), eq(CommonActions.TENANT_ADMIN), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        Enrollment enrollment = new Enrollment();
        enrollment.setDescription("tentative");
        assertThatThrownBy(() -> this.enrollmentManager.createEnrollment(this.tenant, enrollment).block())
                .satisfies(e -> assertThat(refusal(e)).contains("UNAUTHORIZED"));
        assertThat(this.enrollments).as("aucun enrôlement écrit").isEmpty();
        assertThat(enrollment.getDeviceCertificate()).as("aucun certificat émis").isNull();
    }

    private Enrollment enroll() {
        Enrollment enrollment = new Enrollment();
        enrollment.setDescription("appliance atelier 3");
        return this.enrollmentManager.createEnrollment(this.tenant, enrollment).block();
    }

    /** Ce que fait l'agent : le certificat de l'enrôlement, seul, dans un PKCS#12 au mot de passe vide. */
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
    @DisplayName("POST /enrollments : le certificat émis porte locataire, enrôlement, URL de l'API et une échéance ; CN <= 64")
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
    @DisplayName("sans URL configurée ni métadonnée du locataire (graal-admin) : l'extension 2.5.4.87 est omise, pas de 500")
    void enrollmentWithoutEndpoint() {
        this.enrollmentManager.setDevicesApiEndpoint("");
        Enrollment enrollment = enroll();
        assertThat(DeviceManager.extension(enrollment.getDeviceCertificate(), CryptoUtils.ENDPOINT_URL_IDENTIFIER)).isNull();
        this.tenant.getMetadata().any().put("api-endpoint", "https://metadonnee.example");
        assertThat(DeviceManager.extension(enroll().getDeviceCertificate(), CryptoUtils.ENDPOINT_URL_IDENTIFIER)).isEqualTo("https://metadonnee.example");
    }

    @Test
    @DisplayName("POST /devices : le certificat de l'enrôlement crée l'appareil, rend sa clé privée, et ne sert qu'UNE fois")
    void enrollOnce() throws Exception {
        Enrollment enrollment = enroll();
        byte[] p12 = pkcs12(enrollment.getDeviceCertificate());

        Device device = this.deviceManager.createDevice(part(p12)).block();
        assertThat(device).isNotNull();
        assertThat(device.getPrivateKey()).isNotNull();
        assertThat(device.getPublicKey()).isNotNull();
        assertThat(device.getName()).isEqualTo("appliance atelier 3");
        assertThat(this.enrollments).as("l'enrôlement est consommé").isEmpty();

        assertThatThrownBy(() -> this.deviceManager.createDevice(part(p12)).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
    }

    @Test
    @DisplayName("POST /devices : certificat forgé (bonnes extensions, autre clé), enrôlement expiré, PKCS#12 illisible → 400 ENROLLMENT_REFUSED")
    void refusals() throws Exception {
        Enrollment genuine = enroll();
        // Un faux : bonnes extensions, mais émis pour un AUTRE enrôlement (autre clé racine).
        Enrollment other = enroll();
        assertThat(this.deviceManager.enrollmentViolation(this.enrollments.get(genuine.getId()), other.getDeviceCertificate(), NOW))
                .hasValueSatisfying(r -> assertThat(r).contains("not issued for this enrollment"));

        this.clock.set(NOW.plus(Duration.ofDays(8)));
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(genuine.getDeviceCertificate()))).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        this.clock.set(NOW);

        assertThatThrownBy(() -> this.deviceManager.createDevice(part("pas un pkcs12".getBytes())).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate("pas un pkcs12".getBytes()))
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
            clusters: [{name: appareil, cluster: {server: "https://10.75.0.2:6443", certificate-authority-data: Zm9v}}]
            users: [{name: graal, user: {token: jeton-de-test}}]
            contexts: [{name: appareil, context: {cluster: appareil, user: graal, namespace: graal-run}}]
            current-context: appareil
            """;

    @Test
    @DisplayName("PATCH signé par l'appareil : pose son kubeconfig ; un /id patché ne réécrit pas un AUTRE appareil")
    void signedPatchSetsKubeconfigAndCannotRetargetAnotherDevice() throws Exception {
        Device device = enrolledDevice();
        PrivateKey privateKey = device.getPrivateKey();
        device.setPrivateKey(null);
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), privateKey);

        Device patched = copy(device);
        patched.setId("un-autre-appareil");
        patched.setTarget(kubeconfigTarget(KUBECONFIG));
        SignatureAuthenticationToken token = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-patch-000000000001", DeviceRequestVerifierTest.BODY_SHA);

        Device saved = this.deviceManager.updateDevice(this.tenant, device, patched)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(token)).block();
        assertThat(saved.getId()).isEqualTo(device.getId());
        assertThat(saved.getPublicKey()).isEqualTo(device.getPublicKey());
        assertThat(this.devices).doesNotContainKey("un-autre-appareil");
        assertThat(((KubernetesTarget) this.devices.get(device.getId()).getTarget()).getKubeconfig()).startsWith("base64:");

        // Rejouée telle quelle : refusée.
        SignatureAuthenticationToken replay = new SignatureAuthenticationToken(token.getSignature(), token.getMethod(), token.getPath(),
                token.getTenant(), token.getDate(), token.getNonce(), token.getContentSha256());
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, copy(device))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(replay)).block())
                .satisfies(e -> assertThat(refusal(e)).contains("INVALID_SIGNATURE").contains("replayed"));
    }

    @Test
    @DisplayName("cible d'un appareil : kubeconfig seulement — ni in-cluster, ni exec-plugin ; un humain non admin ne la change pas (403)")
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
        // Sans signature (un utilisateur avec DEVICE_EDIT, pas administrateur de la plateforme).
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, patched).block())
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining(DeviceManager.KUBECONFIG_PLATFORM_ADMIN_ONLY);
        // Un changement de nom, lui, passe sous DEVICE_EDIT.
        Device renamed = copy(device);
        renamed.setName("nouveau nom");
        assertThat(this.deviceManager.updateDevice(this.tenant, device, renamed).block().getName()).isEqualTo("nouveau nom");
    }

    @Test
    @DisplayName("un run ne part pas vers un appareil sans kubeconfig (400 DEVICE_NOT_READY) ni inconnu (DEVICE_NOT_FOUND)")
    void runNeedsADeviceWithATarget() throws Exception {
        Device device = enrolledDevice();
        DeviceApiserverPolicy ouverte = new DeviceApiserverPolicy("10.75.0.0/24", "10.42.0.0/16");
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), ouverte).block())
                .satisfies(e -> assertThat(refusal(e)).contains("DEVICE_NOT_READY"));
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.empty(), "inconnu", ouverte).block())
                .satisfies(e -> assertThat(refusal(e)).contains("DEVICE_NOT_FOUND"));
        device.setTarget(kubeconfigTarget(KUBECONFIG));
        // Revue N4 : sans politique, le run est refusé (plus jamais « pas de politique = pas de contrôle »).
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), null).block())
                .satisfies(e -> assertThat(refusal(e)).contains("INVALID_DEVICE_TARGET").contains("no device apiserver policy"));
        assertThat(JobManager.deviceReadyForRun(Mono.just(device), device.getId(), ouverte).block()).isSameAs(device);
        // La liste blanche est relue AU LANCEMENT : vidée depuis l'écriture, le run est refusé.
        DeviceApiserverPolicy fermee = new DeviceApiserverPolicy("", "10.42.0.0/16");
        assertThatThrownBy(() -> JobManager.deviceReadyForRun(Mono.just(device), device.getId(), fermee).block())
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
    @DisplayName("ADR 0025 « cluster externe » : identité seulement vers un device trusted ; clés RGW (fichier, low-code) jamais vers un device")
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

        // Revue de contrôle, point 3 : mot de passe d'entrepôt (migration) et identifiants de registre.
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DatabaseMigrationOptions())))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_NOT_TRUSTED"));
        graal.systems.system.DockerOptions avecRegistre = new graal.systems.system.DockerOptions();
        avecRegistre.setCredentials("secret-registre");
        assertThat(JobManager.deviceRunViolation(device, job(null, avecRegistre)))
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_NOT_TRUSTED"));
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DockerOptions()))).isEmpty();

        device.setTrusted(true);
        assertThat(JobManager.deviceRunViolation(device, job("ident", new graal.systems.system.BashOptions()))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job(null, new graal.systems.system.DatabaseMigrationOptions()))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job(null, avecRegistre))).isEmpty();
        assertThat(JobManager.deviceRunViolation(device, job("ident", new graal.systems.system.BashOptions(), file)))
                .as("même fiable, un device ne reçoit pas les clés RGW du locataire")
                .hasValueSatisfying(e -> assertThat(refusal(e)).contains("DEVICE_S3_UNSUPPORTED"));
    }

    @Test
    @DisplayName("trusted : un device enrôlé naît non fiable ; ni lui (signature) ni un non-admin ne se déclarent fiables ; l'admin plateforme oui")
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

    /** Un PKCS#12 « legacy » (3DES, comme `openssl -legacy`) au nombre d'itérations choisi, mot de passe vide. */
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
    @DisplayName("route publique : un PKCS#12 à 200 000 itérations est refusé (plafond BouncyCastle) ; le même à 2 048 passe")
    void pkcs12IterationCountIsBounded() throws Exception {
        assertThat(System.getProperty(DeviceManager.PKCS12_MAX_ITERATIONS_PROPERTY)).isEqualTo(DeviceManager.PKCS12_MAX_ITERATIONS);
        X509Certificate certificate = enroll().getDeviceCertificate();
        assertThat(DeviceManager.readEnrollmentCertificate(legacyPkcs12(certificate, 2048))).isEqualTo(certificate);
        byte[] lourd = legacyPkcs12(certificate, 200_000);
        assertThatThrownBy(() -> DeviceManager.readEnrollmentCertificate(lourd))
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
    }

    @Test
    @DisplayName("route publique : la signature de l'enrôlement est vérifiée AVANT le quota (un faux n'apprend rien du quota)")
    void signatureBeforeQuota() throws Exception {
        Enrollment genuine = enroll();
        Enrollment other = enroll();
        // Le certificat de « other » présenté contre l'enrôlement de « genuine » : refus de signature.
        this.enrollments.get(genuine.getId()).setPlatformPublicKey(other.getPlatformPublicKey());
        this.enrollments.remove(other.getId());
        QuotaManagerInputPort quotas = Mockito.mock(QuotaManagerInputPort.class);
        when(quotas.canUpdateQuota(any(), anyString(), anyInt())).thenReturn(Mono.just(Tuples.of(false, 0, 0, 1)));
        org.springframework.test.util.ReflectionTestUtils.setField(this.deviceManager, "quotaManagerInputPort", quotas);

        // Vrai certificat de genuine, clé publique d'enrôlement remplacée : signature fausse.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(genuine.getDeviceCertificate()))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED").doesNotContain("QUOTA"));
        Mockito.verifyNoInteractions(quotas);
    }

    /** Un VRAI certificat auto-signé (pas un enrôlement) portant les extensions choisies. */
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
    @DisplayName("revue point 14 : certificat AUTO-SIGNÉ aux extensions arbitraires (bon locataire, vrai enrôlement) → refusé, enrôlement intact")
    void selfSignedCertificateWithArbitraryExtensions() throws Exception {
        Enrollment genuine = enroll();
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("graal-admin", genuine.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        assertThat(this.enrollments).as("un faux ne consomme pas l'enrôlement").containsKey(genuine.getId());
        assertThat(this.devices).isEmpty();
    }

    @Test
    @DisplayName("revue point 14 : mauvais locataire — l'enrôlement de B présenté au nom de A, ou un certificat qui prétend B : refusés")
    void wrongTenant() throws Exception {
        Enrollment deB = this.enrollmentManager.createEnrollment(this.autre, new Enrollment()).block();
        // Un certificat qui annonce le locataire A avec l'enrôlement de B : introuvable chez A.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("graal-admin", deB.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        // Un certificat qui annonce B et son enrôlement, mais n'en vient pas : signature refusée.
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(pkcs12(selfSigned("autre", deB.getId())))).block())
                .satisfies(e -> assertThat(refusal(e)).contains("ENROLLMENT_REFUSED"));
        assertThat(this.devices).isEmpty();

        // Un device de A, une requête dûment signée par lui mais présentée sous X-Tenant B : il n'existe pas chez B.
        Device device = enrolledDevice();
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), device.getPrivateKey());
        SignatureAuthenticationToken sousB = DeviceRequestVerifierTest.signed(keys, "GET", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-tenant-0000000001", SignatureAuthenticationToken.EMPTY_BODY_SHA256);
        assertThat(this.deviceManager.findDeviceById(this.autre, device.getId())
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(sousB)).blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("revue point 6 : enrôlement consommé par une requête concurrente entre la lecture et la création → refusé, aucun device")
    void concurrentConsumption() throws Exception {
        Enrollment enrollment = enroll();
        byte[] p12 = pkcs12(enrollment.getDeviceCertificate());
        EnrollmentRepositoryAdapter repository = (EnrollmentRepositoryAdapter) org.springframework.test.util.ReflectionTestUtils
                .getField(this.deviceManager, "enrollmentRepositoryAdapter");
        // L'autre requête a gagné : la lecture voit encore l'enrôlement, la suppression ne rend rien.
        when(repository.consumeEnrollment(any(), eq(enrollment.getId()))).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> this.deviceManager.createDevice(part(p12)).block())
                .satisfies(e -> assertThat(refusal(e)).isEqualTo(OPAQUE));
        assertThat(this.devices).isEmpty();
    }

    static final String KUBECONFIG_AUTRE_JETON = KUBECONFIG.replace("jeton-de-test", "jeton-renouvele");
    static final String KUBECONFIG_AUTRE_CLUSTER = KUBECONFIG.replace("10.75.0.2", "10.75.0.9");

    @Test
    @DisplayName("revue N3 : un device fiable qui désigne par PATCH signé un AUTRE cluster perd sa confiance ; un renouvellement de jeton la garde")
    void trustFollowsTheCluster() throws Exception {
        Device device = enrolledDevice();
        java.security.KeyPair keys = new java.security.KeyPair(device.getPublicKey(), device.getPrivateKey());
        device.setPrivateKey(null);
        device.setTarget(kubeconfigTarget(KUBECONFIG));
        device.setTrusted(true);
        this.devices.put(device.getId(), device);

        Device renouvele = copy(device);
        renouvele.setTarget(kubeconfigTarget(KUBECONFIG_AUTRE_JETON));
        SignatureAuthenticationToken t1 = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-n3-0000000000001", DeviceRequestVerifierTest.BODY_SHA);
        Device apres1 = this.deviceManager.updateDevice(this.tenant, device, renouvele)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(t1)).block();
        assertThat(apres1.isTrusted()).as("même cluster, jeton renouvelé : la confiance reste").isTrue();

        Device ailleurs = copy(apres1);
        ailleurs.setTarget(kubeconfigTarget(KUBECONFIG_AUTRE_CLUSTER));
        SignatureAuthenticationToken t2 = DeviceRequestVerifierTest.signed(keys, "PATCH", "/api/v1/devices/" + device.getId(),
                NOW, "nonce-n3-0000000000002", DeviceRequestVerifierTest.BODY_SHA);
        Device apres2 = this.deviceManager.updateDevice(this.tenant, apres1, ailleurs)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(t2)).block();
        assertThat(apres2.isTrusted()).as("autre cluster : la confiance tombe").isFalse();
    }

    @Test
    @DisplayName("revue N5 : un humain SANS DEVICE_EDIT est refusé par le RBAC avant tout contrôle de cible")
    @SuppressWarnings("unchecked")
    void rbacBeforeTargetCheck() throws Exception {
        Device device = enrolledDevice();
        when(this.rbac.doIfPermission(any(Tenant.class), eq(CommonActions.DEVICE), eq(device.getId()), eq(CommonActions.DEVICE_EDIT), any(Mono.class)))
                .thenReturn(Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
        Device patched = copy(device);
        // Une cible invalide : sans RBAC d'abord, l'appelant apprendrait pourquoi elle l'est.
        patched.setTarget(kubeconfigTarget("users: [{name: x, user: {exec: {command: id}}}]"));
        assertThatThrownBy(() -> this.deviceManager.updateDevice(this.tenant, device, patched).block())
                .satisfies(e -> assertThat(refusal(e)).contains("UNAUTHORIZED").doesNotContain("exec"));
    }
}
