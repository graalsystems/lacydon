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
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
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
 * The key that signs PDF invoices (PAdES, ADR 0038).
 *
 * <ol>
 *   <li>The operator provides one: a base64 PKCS#12 ({@code GRAAL_BILLING_SIGNING_KEYSTORE}) and its
 *       password ({@code GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD}), both in the vault — the
 *       certificate of a qualified authority, for a signature that counts as proof.</li>
 *   <li>Otherwise graal GENERATES one on first use (RSA 3072, 10-year self-signed certificate in the name of
 *       the issuer), keeps it in {@code s_billing.signing_key}, private key SEALED by the vault (ADR 0015),
 *       in a derivation context specific to this use ({@link #SEALING_CONTEXT}), and re-reads it afterwards: all
 *       invoices carry the same signature, two replicas create only one ({@code on conflict do nothing}
 *       then re-read). It proves integrity and graal origin, not a qualified identity.</li>
 * </ol>
 */
@Slf4j
@Service
public class InvoiceSigningKeys {

    static final String KEY_ID = "default";
    /**
     * Whose value the private key is, for the vault: it binds each one to an organization and a name. The last character is
     * one that PostgreSQL holds in no text, so no organization can ever bear this identifier.
     */
    public static final String SEALING_CONTEXT = "graal-billing-signing\0";
    /** The context of the versions up to 0.2.2: an identifier an organization could take. */
    public static final String FORMER_SEALING_CONTEXT = "graal-billing-signing";

    /** The key and its certificate chain. */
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

    /** The current key, loaded once. */
    public Mono<SigningKey> current() {
        return this.current;
    }

    /** A key kept by an earlier version leaves its former context at startup, without waiting for the next invoice. */
    @EventListener(ApplicationReadyEvent.class)
    public void leaveFormerContextOnStartup() {
        leaveFormerContext().subscribe(
                done -> log.info("Invoice signing key sealed again, in a context no organization can bear"),
                error -> log.error("Invoice signing key not sealed again ({})", error.getClass().getSimpleName()));
    }

    /** The stored key once it has left its former context; empty when there was nothing to do. */
    Mono<SigningKeyRepositoryAdapter.StoredSigningKey> leaveFormerContext() {
        return this.repository.find(KEY_ID).flatMap(this::leaveFormerContext);
    }

    private Mono<SigningKeyRepositoryAdapter.StoredSigningKey> leaveFormerContext(SigningKeyRepositoryAdapter.StoredSigningKey stored) {
        return Blocking.call(() -> sealedAgain(stored))
                .filter(next -> next != stored)
                .flatMap(next -> this.repository.replacePrivateKey(KEY_ID, stored.sealedPrivateKey(), next.sealedPrivateKey()).thenReturn(next));
    }

    /** The key in its context; {@code stored} itself when it already is, or when neither context opens it: {@link #open} says why. */
    private SigningKeyRepositoryAdapter.StoredSigningKey sealedAgain(SigningKeyRepositoryAdapter.StoredSigningKey stored) {
        try {
            this.secrets.open(context(SEALING_CONTEXT), sealKey(KEY_ID), stored.sealedPrivateKey());
            return stored;
        } catch (IllegalStateException elsewhere) {
            String clear;
            try {
                clear = this.secrets.open(context(FORMER_SEALING_CONTEXT), sealKey(KEY_ID), stored.sealedPrivateKey());
            } catch (IllegalStateException nowhere) {
                return stored;
            }
            return new SigningKeyRepositoryAdapter.StoredSigningKey(stored.id(), stored.certificatePem(),
                    this.secrets.seal(context(SEALING_CONTEXT), sealKey(KEY_ID), clear));
        }
    }

    private Mono<SigningKey> load() {
        BillingProperties.Signing signing = this.properties.getSigning();
        if (signing != null && StringUtils.isNotBlank(signing.getKeystore()) && !"<no value>".equals(signing.getKeystore().trim())) {
            return Blocking.call(() -> fromKeystore(signing.getKeystore(), signing.getKeystorePassword()));
        }
        return this.repository.find(KEY_ID)
                .switchIfEmpty(Mono.defer(() -> Blocking.call(this::generate)
                        .flatMap(stored -> this.repository.insertIfAbsent(stored).then(this.repository.find(KEY_ID)))))
                .flatMap(stored -> leaveFormerContext(stored).defaultIfEmpty(stored))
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

    /** The name of a private key in its context. */
    public static String sealKey(String keyId) {
        return "signing-key:" + keyId;
    }

    private static Tenant context(String name) {
        Tenant tenant = new Tenant();
        tenant.setId(name);
        return tenant;
    }

    private SigningKeyRepositoryAdapter.StoredSigningKey generate() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072, new SecureRandom());
        KeyPair pair = generator.generateKeyPair();
        String issuer = StringUtils.defaultIfBlank(this.properties.creditorName(), "graal");
        X500Name subject = new X500Name("CN=" + issuer.replaceAll("[,=+<>#;\"\\\\]", " ") + " - invoice signing, O=graal");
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
        String sealed = this.secrets.seal(context(SEALING_CONTEXT), sealKey(KEY_ID),
                Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
        log.info("Invoice signing key generated ({}), private key sealed", certificate.getSubjectX500Principal());
        return new SigningKeyRepositoryAdapter.StoredSigningKey(KEY_ID, pem, sealed);
    }

    private SigningKey open(SigningKeyRepositoryAdapter.StoredSigningKey stored) throws Exception {
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(stored.certificatePem().getBytes(StandardCharsets.US_ASCII)));
        String clear;
        try {
            clear = this.secrets.open(context(SEALING_CONTEXT), sealKey(KEY_ID), stored.sealedPrivateKey());
        } catch (IllegalStateException e) {
            // The vault names the context, whose last character neither a log nor a column should receive.
            throw new IllegalStateException(e.getMessage().replace("\0", ""));
        }
        byte[] pkcs8 = Base64.getDecoder().decode(clear);
        PrivateKey key = KeyFactory.getInstance(certificate.getPublicKey().getAlgorithm()).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        return new SigningKey(key, List.of(certificate));
    }
}
