package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.CryptoUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.bouncycastle.math.ec.ECPoint;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * La clé de la PLATEFORME qui signe les commandes edge ({@code GRAAL_EDGE_SIGNING_KEY}, PEM EC P-256,
 * propriété {@code graal.edge.signing-key}) et les clés publiques qu'on liste encore pour la rotation
 * ({@code graal.edge.previous-public-keys}).
 *
 * <p>Absente ou illisible : le mode agent est COUPÉ et le dit ({@link #refusal()}), jamais un 500 ni un
 * démarrage refusé — un graal sans site edge n'a pas à en porter une.</p>
 */
@Slf4j
public final class EdgeKeys {

    private final PrivateKey privateKey;
    private final PublicKey publicKey;
    private final String kid;
    private final List<PublicKey> previous;
    private final String refusal;
    private final byte[] codeKey;
    /**
     * La clé qui ENDOSSE la liste des clés ({@code GRAAL_EDGE_ENDORSING_KEY}, protocole v1 §3.1) : pendant
     * une rotation, l'ancienne clé privée, que les devices approuvent déjà. Elle ne signe JAMAIS une
     * commande. Absente : la clé courante signe la liste.
     */
    private final PrivateKey endorsingKey;
    private final PublicKey endorsingPublicKey;

    private EdgeKeys(PrivateKey privateKey, PublicKey publicKey, List<PublicKey> previous, String refusal) {
        this(privateKey, publicKey, previous, refusal, null, null);
    }

    private EdgeKeys(PrivateKey privateKey, PublicKey publicKey, List<PublicKey> previous, String refusal,
                     PrivateKey endorsingKey, PublicKey endorsingPublicKey) {
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.kid = publicKey == null ? null : EdgeCrypto.kid(publicKey);
        this.previous = previous;
        this.refusal = refusal;
        this.endorsingKey = endorsingKey;
        this.endorsingPublicKey = endorsingPublicKey;
        // L'empreinte des codes d'enrôlement (HMAC) : une clé DÉRIVÉE de la clé privée, jamais en base.
        // Un lecteur de la base ne peut pas rejouer les 32^8 codes hors ligne sans elle.
        this.codeKey = privateKey == null ? null
                : EdgeCrypto.sha256(concat("graal-edge-enrollment-code-v1\n".getBytes(StandardCharsets.UTF_8), privateKey.getEncoded()));
    }

    /** Aucune clé : le mode agent est coupé, avec cette raison. */
    public static EdgeKeys disabled(String reason) {
        return new EdgeKeys(null, null, List.of(), reason);
    }

    /** Une clé déjà en mémoire (tests, outillage). */
    public static EdgeKeys of(PrivateKey privateKey) {
        try {
            return new EdgeKeys(privateKey, derivePublicKey(privateKey), List.of(), null);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * @param pem         la clé privée PEM (PKCS#8 ou SEC1) ; les {@code \n} littéraux d'une variable
     *                    d'environnement sont acceptés
     * @param previousPem des clés publiques PEM encore listées par {@code GET /edge/keys}
     */
    public static EdgeKeys load(String pem, List<String> previousPem) {
        return load(pem, previousPem, null);
    }

    /**
     * @param endorsingPem la clé privée PEM qui signe la liste de {@code GET /edge/keys} (§3.1), facultative ;
     *                     illisible ou hors P-256 : ignorée (ERROR), la clé courante signe la liste
     */
    public static EdgeKeys load(String pem, List<String> previousPem, String endorsingPem) {
        return load(pem, previousPem, endorsingPem, false);
    }

    /**
     * @param endorsingRevoked vrai après une FUITE de l'ancienne clé (protocole edge v1 §3.1, « Fuite de A ») : elle signe
     *                         encore la liste — les devices ne l'apprennent que d'elle — mais n'y figure plus, ni ne vérifie
     *                         plus rien : la liste {nouvelle} la retire du trousseau des devices à leur relecture suivante
     */
    public static EdgeKeys load(String pem, List<String> previousPem, String endorsingPem, boolean endorsingRevoked) {
        EdgeKeys keys = loadSigning(pem, previousPem);
        if (!keys.active()) {
            return keys;
        }
        if (StringUtils.isBlank(endorsingPem) || "<no value>".equals(endorsingPem.trim())) {
            if (endorsingRevoked) {
                // Aucune clé ne retire la clé fuitée du trousseau des devices : la liste signée par la courante
                // n'est pas approuvée par les devices enrôlés avant la rotation. Rien n'est listé de plus.
                log.error("Edge : graal.edge.endorsing-key-revoked=true SANS graal.edge.endorsing-key (GRAAL_EDGE_ENDORSING_KEY) — "
                        + "les devices enrôlés avant la rotation n'apprendront pas la nouvelle clé ; poser l'ancienne clé privée "
                        + "ou retirer le drapeau une fois les devices réenrôlés");
            }
            return keys;
        }
        try {
            PrivateKey endorsing = parsePrivateKey(unescape(endorsingPem));
            PublicKey endorsingPublic = derivePublicKey(endorsing);
            if (EdgeCrypto.kid(endorsingPublic).equals(keys.kid)) {
                if (endorsingRevoked) {
                    // La clé déclarée fuitée est celle qui signe les commandes : rien de sûr ne peut partir.
                    log.error("Edge : graal.edge.endorsing-key-revoked=true et la clé qui endosse EST la clé courante ({}) — "
                            + "mode agent coupé : poser une nouvelle GRAAL_EDGE_SIGNING_KEY", keys.kid);
                    return disabled("endorsing key revoked but equals the signing key (" + keys.kid + ")");
                }
                return keys;
            }
            // La clé qui endosse reste LISTÉE : les devices l'approuvent déjà, et les commandes qu'elle a
            // signées avant la rotation se vérifient encore.
            // Sauf après une fuite (endorsingRevoked) : elle ne doit plus rien faire vérifier, pas même un ancien listage.
            List<PublicKey> previous = new ArrayList<>(keys.previous);
            if (endorsingRevoked) {
                previous.removeIf(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(endorsingPublic)));
            } else if (previous.stream().noneMatch(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(endorsingPublic)))) {
                previous.add(endorsingPublic);
            }
            return new EdgeKeys(keys.privateKey, keys.publicKey, Collections.unmodifiableList(previous), null, endorsing, endorsingPublic);
        } catch (GeneralSecurityException | RuntimeException e) {
            // Jamais la valeur : c'est un secret. La liste reste signée par la clé courante.
            log.error("Edge : graal.edge.endorsing-key (GRAAL_EDGE_ENDORSING_KEY) illisible, ignorée{} — la liste des clés est signée "
                    + "par la clé courante, que les devices enrôlés avant la rotation n'approuvent pas ({}: {})",
                    endorsingRevoked ? " (révoquée : retirer aussi sa clé publique de graal.edge.previous-public-keys)" : "",
                    e.getClass().getSimpleName(), e.getMessage());
            return keys;
        }
    }

    private static EdgeKeys loadSigning(String pem, List<String> previousPem) {
        if (StringUtils.isBlank(pem) || "<no value>".equals(pem.trim())) {
            return disabled("no platform signing key (graal.edge.signing-key, GRAAL_EDGE_SIGNING_KEY)");
        }
        try {
            PrivateKey privateKey = parsePrivateKey(unescape(pem));
            PublicKey publicKey = derivePublicKey(privateKey);
            List<PublicKey> previous = new ArrayList<>();
            for (String p : previousPem == null ? List.<String>of() : previousPem) {
                if (StringUtils.isNotBlank(p)) {
                    try {
                        PublicKey key = parsePublicKey(unescape(p));
                        if (!EdgeCrypto.kid(key).equals(EdgeCrypto.kid(publicKey))) {
                            previous.add(key);
                        }
                    } catch (GeneralSecurityException | RuntimeException e) {
                        log.warn("Edge : une clé publique de graal.edge.previous-public-keys est illisible, ignorée ({})", e.getMessage());
                    }
                }
            }
            return new EdgeKeys(privateKey, publicKey, Collections.unmodifiableList(previous), null);
        } catch (GeneralSecurityException | RuntimeException e) {
            // Jamais la valeur dans le journal : c'est un secret.
            return disabled("unreadable platform signing key (" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + ") — a PEM EC P-256 private key is expected in GRAAL_EDGE_SIGNING_KEY");
        }
    }

    static String unescape(String pem) {
        String value = pem.trim();
        if (!value.contains("\n") && value.contains("\\n")) {
            value = value.replace("\\n", "\n");
        }
        return value;
    }

    static PrivateKey parsePrivateKey(String pem) throws GeneralSecurityException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(CryptoUtils.BOUNCY_CASTLE);
            PrivateKey key;
            if (object instanceof PEMKeyPair pair) {
                key = converter.getPrivateKey(pair.getPrivateKeyInfo());
            } else if (object instanceof PrivateKeyInfo info) {
                key = converter.getPrivateKey(info);
            } else {
                throw new GeneralSecurityException("no PEM private key found");
            }
            if (!(key instanceof org.bouncycastle.jce.interfaces.ECPrivateKey)) {
                throw new GeneralSecurityException("the platform signing key must be an EC key");
            }
            return key;
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("unreadable PEM", e);
        }
    }

    static PublicKey parsePublicKey(String pem) throws GeneralSecurityException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            Object object = parser.readObject();
            if (!(object instanceof org.bouncycastle.asn1.x509.SubjectPublicKeyInfo info) || !EdgeCrypto.isNamedP256(info)) {
                throw new GeneralSecurityException("a PEM EC P-256 public key is expected");
            }
            return EdgeCrypto.publicKey(info.getEncoded());
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("unreadable PEM", e);
        }
    }

    /** Q = d·G sur P-256, encodée sur la courbe NOMMÉE (le {@code kid} et le PEM rendu en dépendent). */
    static PublicKey derivePublicKey(PrivateKey privateKey) throws GeneralSecurityException {
        java.math.BigInteger d;
        if (privateKey instanceof org.bouncycastle.jce.interfaces.ECPrivateKey bc) {
            ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
            if (bc.getParameters() == null || !bc.getParameters().getCurve().equals(p256.getCurve())
                    || !bc.getParameters().getG().equals(p256.getG())) {
                throw new GeneralSecurityException("the platform signing key must be on the P-256 curve");
            }
            d = bc.getD();
        } else if (privateKey instanceof java.security.interfaces.ECPrivateKey jdk) {
            if (jdk.getParams().getCurve().getField().getFieldSize() != 256) {
                throw new GeneralSecurityException("the platform signing key must be on the P-256 curve");
            }
            d = jdk.getS();
        } else {
            throw new GeneralSecurityException("the platform signing key must be an EC key");
        }
        ECNamedCurveParameterSpec p256 = ECNamedCurveTable.getParameterSpec("secp256r1");
        ECPoint q = p256.getG().multiply(d).normalize();
        PublicKey key = KeyFactory.getInstance(CryptoUtils.ALGORITHM, CryptoUtils.BOUNCY_CASTLE)
                .generatePublic(new org.bouncycastle.jce.spec.ECPublicKeySpec(q, p256));
        return EdgeCrypto.publicKey(EdgeCrypto.canonicalSpki(key));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Le mode agent est-il utilisable ? */
    public boolean active() {
        return this.privateKey != null;
    }

    /** Pourquoi le mode agent est coupé, vide s'il ne l'est pas. */
    public Optional<String> refusal() {
        return Optional.ofNullable(this.refusal);
    }

    public String kid() {
        return this.kid;
    }

    public PublicKey publicKey() {
        return this.publicKey;
    }

    public String publicKeyPem() {
        return this.publicKey == null ? null : EdgeCrypto.toPem(this.publicKey);
    }

    /** Signe des octets par la clé de la plateforme ; à n'appeler que si {@link #active()}. */
    public byte[] sign(byte[] data) {
        if (this.privateKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        return EdgeCrypto.sign(this.privateKey, data);
    }

    /** {@code GET /edge/keys} : la clé courante d'abord, puis les précédentes. */
    public List<Map<String, String>> listing() {
        List<Map<String, String>> keys = new ArrayList<>();
        if (this.publicKey != null) {
            keys.add(entry(this.publicKey));
        }
        for (PublicKey key : this.previous) {
            keys.add(entry(key));
        }
        return keys;
    }

    /** La clé qui endosse la liste est-elle déclarée fuitée (signe la liste sans y figurer) ? */
    public boolean endorsingRevoked() {
        return this.endorsingPublicKey != null && this.previous.stream()
                .noneMatch(k -> EdgeCrypto.kid(k).equals(EdgeCrypto.kid(this.endorsingPublicKey)));
    }

    /** Le {@code kid} de la clé qui signe la liste (§3.1) : celle qui endosse, sinon la courante. */
    public String listSignerKid() {
        return this.endorsingPublicKey != null ? EdgeCrypto.kid(this.endorsingPublicKey) : this.kid;
    }

    /**
     * {@code GET /edge/keys} (protocole v1 §3.1) : une enveloppe §3 dont le message est de {@code kind: keys}
     * et porte la liste COMPLÈTE ; signée par la clé qui endosse, sinon par la courante (jamais une
     * commande n'est signée par la clé qui endosse). Les octets JSON signés sont ceux de {@code payload}.
     */
    public EdgeEnvelope signedListing(String id, java.time.Instant at) {
        if (this.privateKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("v", EdgeMessages.VERSION);
        message.put("id", id);
        message.put("kind", KIND_KEYS);
        message.put("at", at.toEpochMilli());
        message.put("body", Map.of("keys", listing()));
        byte[] payload = EdgeJson.write(message);
        PrivateKey signer = this.endorsingKey != null ? this.endorsingKey : this.privateKey;
        return new EdgeEnvelope(payload, EdgeCrypto.sign(signer, payload), listSignerKid());
    }

    /** Le {@code kind} du message de la liste des clés (§3.1). */
    public static final String KIND_KEYS = "keys";

    private static Map<String, String> entry(PublicKey key) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("kid", EdgeCrypto.kid(key));
        entry.put("public_key_pem", EdgeCrypto.toPem(key));
        return entry;
    }

    /** L'empreinte (HMAC-SHA256, hex) d'un code d'enrôlement normalisé ; la seule forme stockée. */
    public String codeDigest(String normalizedCode) {
        if (this.codeKey == null) {
            throw new IllegalStateException("edge disabled: " + this.refusal);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.codeKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(normalizedCode.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
