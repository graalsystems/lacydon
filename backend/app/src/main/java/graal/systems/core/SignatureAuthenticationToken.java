package graal.systems.core;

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

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.util.Assert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Locale;

/**
 * La requête SIGNÉE d'un appareil ({@code Authorization: GRAAL-HMAC-SHA256 <signature>}), sur les
 * deux seules routes qui l'acceptent ({@code GET} et {@code PATCH /api/v1/devices/{id}}).
 *
 * <h2>Ce qui est signé (ADR 0027)</h2>
 * <p>Le legacy signait {@code "<deviceId>\n"} et rien d'autre : une chaîne CONSTANTE. Une
 * signature capturée une fois (journal d'un proxy, capture réseau, {@code set -x} de l'agent)
 * valait pour toujours, et pour n'importe quel corps — donc pour réécrire le
 * {@code target.kubeconfig} de l'appareil et envoyer ses runs vers un autre cluster. La signature
 * porte désormais la requête entière : voir {@link #canonicalPayload()}. Le nom du schéma
 * ({@code GRAAL-HMAC-SHA256}) est hérité : c'est une signature ECDSA P-256 / SHA-256, pas un HMAC.</p>
 *
 * <p>Ce jeton ne vérifie rien lui-même : il transporte les éléments de la requête jusqu'au domaine
 * ({@code DeviceManager}), qui vérifie la signature contre la clé publique de l'appareil, la
 * fenêtre de validité de {@link #getDate()} et l'unicité de {@link #getNonce()}.</p>
 */
public class SignatureAuthenticationToken extends AbstractAuthenticationToken {

    /** Préfixe de l'en-tête {@code Authorization}. */
    public static final String SCHEME = "GRAAL-HMAC-SHA256";
    /** Version du format signé : première ligne de {@link #canonicalPayload()}. */
    public static final String PAYLOAD_VERSION = "GRAAL-DEVICE-V2";
    /** Instant de la signature, en secondes depuis l'époque Unix (UTC). */
    public static final String DATE_HEADER = "X-Graal-Date";
    /** Valeur à usage unique choisie par l'appareil, 16 à 128 caractères {@code [A-Za-z0-9_-]}. */
    public static final String NONCE_HEADER = "X-Graal-Nonce";
    /** SHA-256 hexadécimal (minuscules) du corps exact envoyé. Obligatoire sur un PATCH. */
    public static final String CONTENT_SHA256_HEADER = "X-Graal-Content-SHA256";
    /** SHA-256 d'un corps vide. */
    public static final String EMPTY_BODY_SHA256 = sha256Hex(new byte[0]);

    private final String signature;
    private final String method;
    private final String path;
    private final String tenant;
    private final String date;
    private final String nonce;
    private final String contentSha256;

    /**
     * L'appareil pour lequel CETTE requête a déjà été vérifiée. Un {@code PATCH} relit l'appareil
     * (vérification) puis le met à jour (vérification) : sans cette marque, la seconde tomberait sur
     * le nonce que la première vient d'enregistrer. Un rejeu fabrique un NOUVEAU jeton, sans marque.
     */
    private volatile String verifiedDeviceId;

    /** Signature seule : la forme du legacy, sans en-têtes. Refusée par le domaine (ADR 0027). */
    public SignatureAuthenticationToken(String signature) {
        this(signature, null, null, null, null, null, null);
    }

    public SignatureAuthenticationToken(String signature, String method, String path, String tenant,
                                        String date, String nonce, String contentSha256) {
        super(Collections.emptyList());
        Assert.hasText(signature, "signature cannot be empty");
        this.signature = signature;
        this.method = method;
        this.path = path;
        this.tenant = tenant;
        this.date = date;
        this.nonce = nonce;
        this.contentSha256 = contentSha256 == null ? null : contentSha256.toLowerCase(Locale.ROOT);
        this.setAuthenticated(true);
    }

    public String getSignature() {
        return this.signature;
    }

    public String getMethod() {
        return this.method;
    }

    public String getPath() {
        return this.path;
    }

    public String getTenant() {
        return this.tenant;
    }

    public String getDate() {
        return this.date;
    }

    public String getNonce() {
        return this.nonce;
    }

    /** L'empreinte annoncée du corps, ou celle d'un corps vide quand l'en-tête est absent. */
    public String getContentSha256() {
        return this.contentSha256 == null ? EMPTY_BODY_SHA256 : this.contentSha256;
    }

    public boolean hasContentSha256() {
        return this.contentSha256 != null;
    }

    /** Vrai si la requête porte les éléments du format v2 (sinon : signature du legacy). */
    public boolean isComplete() {
        return this.method != null && this.path != null && this.date != null && this.nonce != null;
    }

    /**
     * La chaîne signée, une ligne par élément, sans saut de ligne final :
     * <pre>
     * GRAAL-DEVICE-V2
     * &lt;MÉTHODE&gt;              ex. PATCH
     * &lt;chemin&gt;               ex. /api/v1/devices/3f0c…
     * &lt;X-Tenant&gt;
     * &lt;X-Graal-Date&gt;         secondes Unix
     * &lt;X-Graal-Nonce&gt;
     * &lt;X-Graal-Content-SHA256&gt; empreinte du corps (celle d'un corps vide sur un GET)
     * </pre>
     */
    public String canonicalPayload() {
        return String.join("\n",
                PAYLOAD_VERSION,
                this.method == null ? "" : this.method.toUpperCase(Locale.ROOT),
                this.path == null ? "" : this.path,
                this.tenant == null ? "" : this.tenant,
                this.date == null ? "" : this.date,
                this.nonce == null ? "" : this.nonce,
                getContentSha256());
    }

    /** Le corps reçu est-il celui que l'appareil a signé ? */
    public boolean matchesBody(byte[] body) {
        return MessageDigest.isEqual(
                getContentSha256().getBytes(StandardCharsets.US_ASCII),
                sha256Hex(body == null ? new byte[0] : body).getBytes(StandardCharsets.US_ASCII));
    }

    public boolean isVerifiedFor(String deviceId) {
        return deviceId != null && deviceId.equals(this.verifiedDeviceId);
    }

    public void markVerifiedFor(String deviceId) {
        this.verifiedDeviceId = deviceId;
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Object getCredentials() {
        return this.getSignature();
    }

    @Override
    public Object getPrincipal() {
        return this.getSignature();
    }
}
