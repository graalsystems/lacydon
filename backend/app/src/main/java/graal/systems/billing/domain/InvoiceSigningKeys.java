package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.adapter.SigningKeyRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.reactive.Blocking;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;

/**
 * La clé qui signe les factures PDF (PAdES, ADR 0038).
 *
 * <ol>
 *   <li>L'opérateur en fournit une : un PKCS#12 en base64 ({@code GRAAL_BILLING_SIGNING_KEYSTORE}) et son
 *       mot de passe ({@code GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD}), tous deux dans le coffre — le
 *       certificat d'une autorité qualifiée, pour une signature qui vaut preuve.</li>
 *   <li>Sinon graal en GÉNÈRE une au premier usage (RSA 3072, certificat auto-signé de 10 ans au nom de
 *       l'émetteur), la garde dans {@code s_billing.signing_key}, clé privée SCELLÉE par le coffre (ADR 0015 ;
 *       contexte de dérivation {@value #SEALING_CONTEXT}, propre à cet usage), et la relit ensuite : toutes
 *       les factures portent la même signature, deux répliques n'en créent qu'une ({@code on conflict do nothing}
 *       puis relecture). Elle prouve l'intégrité et l'origine graal, pas une identité qualifiée.</li>
 * </ol>
 */
@Slf4j
@Service
public class InvoiceSigningKeys {

    static final String KEY_ID = "default";
    static final String SEALING_CONTEXT = "graal-billing-signing";

    /** La clé et sa chaîne de certificats. */
    public record SigningKey(PrivateKey privateKey, List<X509Certificate> chain) {
        public X509Certificate certificate() {
            return this.chain.get(0);
        }

        @Override
        public String toString() {
            return "SigningKey[" + certificate().getSubjectX500Principal() + "]";
        }
    }

    private final SigningKeyRepositoryAdapter repository;
    private final TenantSecretStore secrets;
    private final BillingProperties properties;
    private final Mono<SigningKey> current;

    public InvoiceSigningKeys(SigningKeyRepositoryAdapter repository, TenantSecretStore secrets, BillingProperties properties) {
        this.repository = repository;
        this.secrets = secrets;
        this.properties = properties;
        this.current = Mono.defer(this::load).cache(key -> java.time.Duration.ofDays(3650), e -> java.time.Duration.ZERO, () -> java.time.Duration.ZERO);
    }

    /** La clé courante, chargée une fois. */
    public Mono<SigningKey> current() {
        return this.current;
    }

    private Mono<SigningKey> load() {
        BillingProperties.Signing signing = this.properties.getSigning();
        if (signing != null && StringUtils.isNotBlank(signing.getKeystore()) && !"<no value>".equals(signing.getKeystore().trim())) {
            return Blocking.call(() -> fromKeystore(signing.getKeystore(), signing.getKeystorePassword()));
        }
        return this.repository.find(KEY_ID)
                .switchIfEmpty(Mono.defer(() -> Blocking.call(this::generate)
                        .flatMap(stored -> this.repository.insertIfAbsent(stored).then(this.repository.find(KEY_ID)))))
                .flatMap(stored -> Blocking.call(() -> open(stored)));
    }

    static SigningKey fromKeystore(String base64, String password) throws Exception {
        char[] secret = password == null ? new char[0] : password.toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(Base64.getMimeDecoder().decode(base64.trim())), secret);
        Enumeration<String> aliases = store.aliases();
        while (aliases.hasMoreElements()) {
            String alias = aliases.nextElement();
            if (store.isKeyEntry(alias)) {
                List<X509Certificate> chain = new ArrayList<>();
                for (Certificate c : store.getCertificateChain(alias)) {
                    chain.add((X509Certificate) c);
                }
                log.info("Invoice signing key loaded from the configured keystore ({})", chain.get(0).getSubjectX500Principal());
                return new SigningKey((PrivateKey) store.getKey(alias, secret), chain);
            }
        }
        throw new IllegalStateException("GRAAL_BILLING_SIGNING_KEYSTORE holds no private key");
    }

    private Tenant sealingContext() {
        Tenant tenant = new Tenant();
        tenant.setId(SEALING_CONTEXT);
        return tenant;
    }

    private SigningKeyRepositoryAdapter.StoredSigningKey generate() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072, new SecureRandom());
        KeyPair pair = generator.generateKeyPair();
        String issuer = StringUtils.defaultIfBlank(this.properties.creditorName(), "graal");
        X500Name subject = new X500Name("CN=" + issuer.replaceAll("[,=+<>#;\"\\\\]", " ") + " - signature des factures, O=graal");
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, new BigInteger(127, new SecureRandom()),
                Date.from(now.minus(1, ChronoUnit.DAYS)), Date.from(now.plus(3650, ChronoUnit.DAYS)), subject, pair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.nonRepudiation));
        builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_emailProtection));
        X509Certificate certificate = new JcaX509CertificateConverter()
                .getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
        String pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(certificate.getEncoded()) + "\n-----END CERTIFICATE-----\n";
        String sealed = this.secrets.seal(sealingContext(), "signing-key:" + KEY_ID,
                Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
        log.info("Invoice signing key generated ({}), private key sealed", certificate.getSubjectX500Principal());
        return new SigningKeyRepositoryAdapter.StoredSigningKey(KEY_ID, pem, sealed);
    }

    private SigningKey open(SigningKeyRepositoryAdapter.StoredSigningKey stored) throws Exception {
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(stored.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        byte[] pkcs8 = Base64.getDecoder().decode(this.secrets.open(sealingContext(), "signing-key:" + KEY_ID, stored.sealedPrivateKey()));
        PrivateKey key = KeyFactory.getInstance(certificate.getPublicKey().getAlgorithm()).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        return new SigningKey(key, List.of(certificate));
    }
}
