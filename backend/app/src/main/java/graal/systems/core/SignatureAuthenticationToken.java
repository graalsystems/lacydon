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
 * The SIGNED request of a device ({@code Authorization: GRAAL-HMAC-SHA256 <signature>}), on the
 * only two routes that accept it ({@code GET} and {@code PATCH /api/v1/devices/{id}}).
 *
 * <h2>What is signed (ADR 0027)</h2>
 * <p>The legacy code signed {@code "<deviceId>\n"} and nothing else: a CONSTANT string. A
 * signature captured once (a proxy log, a network capture, the agent's {@code set -x})
 * was valid forever, and for any body — hence to rewrite the device's
 * {@code target.kubeconfig} and send its runs to another cluster. The signature
 * now covers the whole request: see {@link #canonicalPayload()}. The name of the scheme
 * ({@code GRAAL-HMAC-SHA256}) is inherited: it is an ECDSA P-256 / SHA-256 signature, not an HMAC.</p>
 *
 * <p>This token verifies nothing itself: it carries the elements of the request to the domain
 * ({@code DeviceManager}), which verifies the signature against the device's public key, the
 * validity window of {@link #getDate()} and the uniqueness of {@link #getNonce()}.</p>
 */
public class SignatureAuthenticationToken extends AbstractAuthenticationToken {

    /** Prefix of the {@code Authorization} header. */
    public static final String SCHEME = "GRAAL-HMAC-SHA256";
    /** Version of the signed format: first line of {@link #canonicalPayload()}. */
    public static final String PAYLOAD_VERSION = "GRAAL-DEVICE-V2";
    /** Instant of the signature, in seconds since the Unix epoch (UTC). */
    public static final String DATE_HEADER = "X-Graal-Date";
    /** Single-use value chosen by the device, 16 to 128 characters {@code [A-Za-z0-9_-]}. */
    public static final String NONCE_HEADER = "X-Graal-Nonce";
    /** Hexadecimal (lower case) SHA-256 of the exact body sent. Mandatory on a PATCH. */
    public static final String CONTENT_SHA256_HEADER = "X-Graal-Content-SHA256";
    /** SHA-256 of an empty body. */
    public static final String EMPTY_BODY_SHA256 = sha256Hex(new byte[0]);

    private final String signature;
    private final String method;
    private final String path;
    private final String tenant;
    private final String date;
    private final String nonce;
    private final String contentSha256;

    /**
     * The device for which THIS request has already been verified. A {@code PATCH} re-reads the device
     * (verification) then updates it (verification): without this mark, the second would hit
     * the nonce that the first has just recorded. A replay makes a NEW token, without the mark.
     */
    private volatile String verifiedDeviceId;

    /** Signature alone: the legacy form, without headers. Refused by the domain (ADR 0027). */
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

    /** The announced digest of the body, or that of an empty body when the header is absent. */
    public String getContentSha256() {
        return this.contentSha256 == null ? EMPTY_BODY_SHA256 : this.contentSha256;
    }

    public boolean hasContentSha256() {
        return this.contentSha256 != null;
    }

    /** True if the request carries the elements of the v2 format (otherwise: legacy signature). */
    public boolean isComplete() {
        return this.method != null && this.path != null && this.date != null && this.nonce != null;
    }

    /**
     * The signed string, one line per element, without a trailing newline:
     * <pre>
     * GRAAL-DEVICE-V2
     * &lt;METHOD&gt;               e.g. PATCH
     * &lt;path&gt;                 e.g. /api/v1/devices/3f0c…
     * &lt;X-Tenant&gt;
     * &lt;X-Graal-Date&gt;         Unix seconds
     * &lt;X-Graal-Nonce&gt;
     * &lt;X-Graal-Content-SHA256&gt; body digest (that of an empty body on a GET)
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

    /** Is the received body the one the device signed? */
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
