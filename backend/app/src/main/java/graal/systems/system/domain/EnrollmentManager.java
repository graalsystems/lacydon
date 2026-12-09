package graal.systems.system.domain;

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

import graal.systems.system.CryptoUtils;
import graal.systems.system.Enrollment;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.system.port.EnrollmentManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.core.Quotas;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERUTF8String;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.CertIOException;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.PKCS10CertificationRequestBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.io.IOException;
import java.math.BigInteger;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class EnrollmentManager implements EnrollmentManagerInputPort {
    private final EnrollmentRepositoryAdapter enrollmentRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final RbacService rbacService;

    /**
     * Durée de validité d'un enrôlement (ADR 0027) : le certificat émis porte cette échéance
     * ({@code notAfter}), et {@code DeviceManager#createDevice} refuse un enrôlement plus ancien.
     * Le legacy émettait des certificats valables jusqu'en 2035 : un certificat oublié dans une clé
     * USB restait un droit d'enrôlement pendant dix ans.
     */
    @Value("${graal.devices.enrollment.ttl:P7D}")
    private Duration enrollmentTtl = Duration.ofDays(7);

    /**
     * L'URL de l'API telle que l'APPAREIL la joint (par son tunnel WireGuard), écrite dans le
     * certificat (extension 2.5.4.87) pour que l'agent la lise sans configuration. Prioritaire sur
     * les métadonnées {@code api-endpoint-internal} / {@code api-endpoint} du locataire (le legacy),
     * que {@code graal-admin} n'a pas. Vide partout : l'extension est omise et l'agent exige
     * {@code GRAAL_API}.
     */
    @Value("${graal.devices.api-endpoint:}")
    private String devicesApiEndpoint = "";

    /** Marge accordée aux horloges : un certificat est valable depuis 5 minutes avant sa création. */
    static final Duration CLOCK_MARGIN = Duration.ofMinutes(5);

    void setEnrollmentTtl(Duration enrollmentTtl) {
        this.enrollmentTtl = enrollmentTtl;
    }

    void setDevicesApiEndpoint(String devicesApiEndpoint) {
        this.devicesApiEndpoint = devicesApiEndpoint;
    }

    /** L'URL de l'API écrite dans le certificat, ou {@code null} si personne ne l'a configurée. */
    String deviceApiEndpoint(Tenant tenant) {
        if (StringUtils.isNotBlank(this.devicesApiEndpoint)) {
            return this.devicesApiEndpoint.trim();
        }
        if (tenant.getMetadata() == null) {
            return null;
        }
        Object endpoint = tenant.getMetadata().any().get("api-endpoint-internal");
        if (endpoint == null || StringUtils.isBlank(endpoint.toString())) {
            endpoint = tenant.getMetadata().any().get("api-endpoint");
        }
        return endpoint == null || StringUtils.isBlank(endpoint.toString()) ? null : endpoint.toString().trim();
    }

    @Override
    public Mono<Page<Enrollment>> findEnrollments(Tenant tenant, Pageable pageable) {
        return this.enrollmentRepositoryAdapter.findAllEnrollments(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasPermission(tenant, b, CommonActions.ENROLLMENT_READ))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    @Override
    public Mono<Enrollment> findEnrollmentById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.ENROLLMENT, id, CommonActions.ENROLLMENT_READ,
                this.enrollmentRepositoryAdapter.findEnrollmentById(tenant, id));
    }

    @Override
    public Mono<Enrollment> createEnrollment(Tenant tenant, Enrollment enrollment) {
        // Revue sécurité du 2026-10-01 (point 1, bloquant) : aucune permission n'était vérifiée. Tout
        // jeton du locataire — un agent MCP compris — pouvait émettre un certificat, devenir device,
        // recevoir la clé privée et poser par PATCH signé un kubeconfig choisi par lui, c'est-à-dire
        // faire agir graal-api sur un cluster arbitraire en contournant R0.4. Un enrôlement donne
        // une cible d'exécution au locataire : même droit que la création d'une infrastructure.
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                Mono.defer(() -> issueEnrollment(tenant, enrollment)));
    }

    private Mono<Enrollment> issueEnrollment(Tenant tenant, Enrollment enrollment) {
        return this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.ENROLLMENTS_MAX, 1)
                .flatMap(b -> {
                    if (b.getT1()) {
                        String id = UUID.randomUUID().toString();

                        log.info("Create enrollment {} for {}/{}", enrollment.getDescription(), tenant.getName(), tenant.getId());
                        Instant now = this.instantFactory.now();
                        enrollment.setUpdated(now);
                        enrollment.setCreated(now);
                        enrollment.setId(id);

                        SecureRandom random = new SecureRandom();

                        try {
                            KeyPairGenerator keyPairGenerator = CryptoUtils.getKeyPairGenerator(random);

                            Date notBefore = Date.from(now.minus(CLOCK_MARGIN));
                            Date notAfter = Date.from(now.plus(this.enrollmentTtl));
                            Tuple2<X509Certificate, KeyPair> rootCertAndKey = createRootCertAndKey(tenant, id, random, keyPairGenerator, notBefore, notAfter);
                            enrollment.setPlatformPublicKey(rootCertAndKey.getT1().getPublicKey());

                            X509Certificate deviceCertificate = createIssuedCertAndKey(tenant, id, random, keyPairGenerator,
                                    rootCertAndKey.getT1(), rootCertAndKey.getT2().getPrivate(), notBefore, notAfter, deviceApiEndpoint(tenant));
                            enrollment.setDeviceCertificate(deviceCertificate);

                        } catch (GeneralSecurityException | IOException | OperatorCreationException e) {
                            log.error("Error while generating certificates", e);
                            return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                        }

                        return this.enrollmentRepositoryAdapter.createEnrollment(tenant, enrollment)
                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, 1).thenReturn(p));
                    }
                    return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("enrollments", b.getT2(), b.getT3(), b.getT4()));
                })
                .flatMap(p -> this.rbacService.assignForCurrentUser(tenant, CommonRoles.ENROLLMENT_OWNER, CommonActions.ENROLLMENT, p.getId()).thenReturn(p))
                // ADR 0085 §7 : le code d'enrôlement edge et la commande d'installation, rendus UNE fois.
                .flatMap(p -> this.edgeEnrollmentCodeAdapter == null ? Mono.just(p) : this.edgeEnrollmentCodeAdapter.issueCode(tenant, p));
    }

    /**
     * Le code d'enrôlement edge (ADR 0085). Par CHAMP et facultatif : les tests de ce gestionnaire le
     * construisent avec ses arguments positionnels, et le mode agent peut ne pas être monté.
     */
    @lombok.Setter
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private graal.systems.system.adapter.EdgeEnrollmentCodeAdapter edgeEnrollmentCodeAdapter;

    private static Tuple2<X509Certificate, KeyPair> createRootCertAndKey(Tenant tenant, String id, SecureRandom random, KeyPairGenerator keyPairGenerator,
                                                                         Date notBefore, Date notAfter) throws GeneralSecurityException, OperatorCreationException, CertIOException {
        // First step is to create a root certificate
        // First Generate a KeyPair,
        // then a random serial number
        // then generate a certificate using the KeyPair
        KeyPair rootKeyPair = keyPairGenerator.generateKeyPair();
        BigInteger rootSerialNum = new BigInteger(Long.toString(random.nextLong()));

        // Issued By and Issued To same for root certificate.
        // CN <= 64 caracteres (RFC 5280, ub-common-name) : BouncyCastle 1.86 le fait respecter et
        // levait IllegalArgumentException sur « Root certificate for enrollment <uuid> » (68) —
        // POST /enrollments rendait 500 a chaque appel (mesure du 2026-09-30 sur la pile locale).
        X500Name rootCertSubject = new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.O, "GraalSystems")
                .addRDN(BCStyle.OU, tenant.getId())
                .addRDN(BCStyle.CN, "graal enrollment root " + id)
                .build();
        ContentSigner rootCertContentSigner = new JcaContentSignerBuilder(CryptoUtils.SIGNATURE_ALGORITHM)
                .setProvider(CryptoUtils.BC_PROVIDER)
                .build(rootKeyPair.getPrivate());
        X509v3CertificateBuilder rootCertBuilder = new JcaX509v3CertificateBuilder(
                rootCertSubject,
                rootSerialNum,
                notBefore,
                notAfter,
                rootCertSubject,
                rootKeyPair.getPublic());

        // Add Extensions
        // A BasicConstraint to mark root certificate as CA certificate
        JcaX509ExtensionUtils rootCertExtUtils = new JcaX509ExtensionUtils();
        rootCertBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        rootCertBuilder.addExtension(Extension.subjectKeyIdentifier, false, rootCertExtUtils.createSubjectKeyIdentifier(rootKeyPair.getPublic()));

        // Create a cert holder and export to X509Certificate
        X509CertificateHolder rootCertHolder = rootCertBuilder.build(rootCertContentSigner);
        X509Certificate rootCert = new JcaX509CertificateConverter().setProvider(CryptoUtils.BC_PROVIDER).getCertificate(rootCertHolder);

        return Tuples.of(rootCert, rootKeyPair);
    }

    private static X509Certificate createIssuedCertAndKey(Tenant tenant, String id, SecureRandom random, KeyPairGenerator keyPairGenerator,
                                                          X509Certificate rootCertificate, PrivateKey rootPrivateKey,
                                                          Date notBefore, Date notAfter, String apiEndpoint) throws GeneralSecurityException, OperatorCreationException, IOException {
        // Generate a new KeyPair and sign it using the Root Cert Private Key
        // by generating a CSR (Certificate Signing Request)
        X500Name issuedCertSubject = new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.O, "GraalSystems")
                .addRDN(BCStyle.OU, tenant.getId())
                .addRDN(BCStyle.CN, "graal enrollment " + id)
                .build();
        BigInteger issuedCertSerialNum = new BigInteger(Long.toString(random.nextLong()));
        KeyPair issuedCertKeyPair = keyPairGenerator.generateKeyPair();

        PKCS10CertificationRequestBuilder p10Builder = new JcaPKCS10CertificationRequestBuilder(issuedCertSubject, issuedCertKeyPair.getPublic());
        JcaContentSignerBuilder csrBuilder = new JcaContentSignerBuilder(CryptoUtils.SIGNATURE_ALGORITHM).setProvider(CryptoUtils.BC_PROVIDER);

        // Sign the new KeyPair with the root cert Private Key
        ContentSigner csrContentSigner = csrBuilder.build(rootPrivateKey);
        PKCS10CertificationRequest csr = p10Builder.build(csrContentSigner);

        // Use the Signed KeyPair and CSR to generate an issued Certificate
        // Here serial number is randomly generated. In general, CAs use
        // a sequence to generate Serial number and avoid collisions
        X509v3CertificateBuilder issuedCertBuilder = new X509v3CertificateBuilder(
                new X500Name(rootCertificate.getSubjectX500Principal().getName()),
                issuedCertSerialNum,
                notBefore,
                notAfter,
                csr.getSubject(),
                csr.getSubjectPublicKeyInfo());

        JcaX509ExtensionUtils issuedCertExtUtils = new JcaX509ExtensionUtils();

        // Add Extensions
        // Use BasicConstraints to say that this Cert is not a CA
        issuedCertBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));

        // Add Issuer cert identifier as Extension
        issuedCertBuilder.addExtension(Extension.authorityKeyIdentifier, false, issuedCertExtUtils.createAuthorityKeyIdentifier(rootCertificate));
        issuedCertBuilder.addExtension(Extension.subjectKeyIdentifier, false, issuedCertExtUtils.createSubjectKeyIdentifier(csr.getSubjectPublicKeyInfo()));

        // Add intended key usage extension if needed
        issuedCertBuilder.addExtension(Extension.keyUsage, false, new KeyUsage(KeyUsage.keyEncipherment));

        // Add DNS name is cert is to used for SSL
//        issuedCertBuilder.addExtension(Extension.subjectAlternativeName, false, new DERSequence(new ASN1Encodable[]{
//                new GeneralName(GeneralName.dNSName, "mydomain.local"),
//                new GeneralName(GeneralName.iPAddress, "127.0.0.1")
//        }));

        issuedCertBuilder.addExtension(new ASN1ObjectIdentifier(CryptoUtils.TENANT_ID_IDENTIFIER).intern(), false, new DERUTF8String(tenant.getId()));
        issuedCertBuilder.addExtension(new ASN1ObjectIdentifier(CryptoUtils.ENROLLMENT_ID_IDENTIFIER).intern(), false, new DERUTF8String(id));
        // Le legacy faisait `getOrDefault(...).toString()` : NPE, donc 500, pour tout locataire sans
        // `api-endpoint` (c'est le cas de graal-admin). Sans URL connue, l'extension est omise.
        if (apiEndpoint != null) {
            issuedCertBuilder.addExtension(new ASN1ObjectIdentifier(CryptoUtils.ENDPOINT_URL_IDENTIFIER).intern(), false, new DERUTF8String(apiEndpoint));
        }

        X509CertificateHolder issuedCertHolder = issuedCertBuilder.build(csrContentSigner);
        X509Certificate issuedCert = new JcaX509CertificateConverter().setProvider(CryptoUtils.BC_PROVIDER).getCertificate(issuedCertHolder);

        return issuedCert;
    }

    @Override
    public Mono<Enrollment> deleteEnrollmentById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.ENROLLMENT, id, CommonActions.ENROLLMENT_DELETE,
                this.enrollmentRepositoryAdapter.findEnrollmentById(tenant, id)
                        .flatMap(r -> this.enrollmentRepositoryAdapter.deleteEnrollment(tenant, r)
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.ENROLLMENTS_MAX, -1))
                                .thenReturn(r)
                        )
        )
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.ENROLLMENT, deleted.getId()).thenReturn(deleted));
    }
}
