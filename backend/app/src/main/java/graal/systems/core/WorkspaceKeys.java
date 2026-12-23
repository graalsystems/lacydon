package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The DERIVED secrets of workspaces (ADR 0028), from a single key:
 * {@code platform.workspace.proxy-cookie-secret} ({@code GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET}).
 *
 * <ul>
 *   <li>{@link #toolCredential}: the credential that the workspace tool expects (Jupyter token,
 *       code-server's {@code HASHED_PASSWORD}). Derived, never stored: the template puts it in the
 *       pod, the graal-api relay recomputes it and injects it on every request.</li>
 *   <li>{@link #sign} / {@link #verify} with {@link Purpose#TICKET}: the single-use ticket (60 s)
 *       that the console exchanges for the cookie, on the workspace host;</li>
 *   <li>with {@link Purpose#SESSION}: the {@code graal_ws} cookie of the workspace host.</li>
 * </ul>
 * <p>One prefix per use ({@code tool:}, {@code ticket:}, {@code session:}): a value signed for
 * one is never valid for another. Without a key, or with a key of fewer than {@value #MIN_KEY_BYTES}
 * bytes, workspaces answer 501 {@code feature_disabled}. Declared by
 * {@code CoreBeans}.</p>
 */
@Slf4j
public class WorkspaceKeys {

    public static final String FEATURE = "workspace-proxy";
    static final int MIN_KEY_BYTES = 16;

    /** What a value signs: a ticket is not valid as a session, and vice versa. */
    public enum Purpose {
        TICKET, SESSION
    }

    private final byte[] key;

    public WorkspaceKeys(String secret) {
        byte[] bytes = StringUtils.isBlank(secret) ? null : secret.trim().getBytes(StandardCharsets.UTF_8);
        if (bytes != null && bytes.length < MIN_KEY_BYTES) {
            log.error("platform.workspace.proxy-cookie-secret is {} bytes long (minimum {}): workspaces DISABLED (501)",
                    bytes.length, MIN_KEY_BYTES);
            bytes = null;
        }
        this.key = bytes;
    }

    public boolean enabled() {
        return this.key != null;
    }

    /** The credential of the {@code type} tool for workspace {@code workspaceId}: 64 hexadecimal characters. */
    public String toolCredential(String type, String workspaceId) {
        return HexFormat.of().formatHex(hmac("tool:" + type + ":" + workspaceId));
    }

    /**
     * The signed content: who, on which workspace, of which type, until when. {@code nonce} makes a
     * ticket unique (consumed once); empty for a session.
     */
    public record Session(String tenantId, String workspaceId, String type, String userId, long expiresAt, String nonce,
                          String namespace) {

        public Session(String tenantId, String workspaceId, String type, String userId, long expiresAt, String nonce) {
            this(tenantId, workspaceId, type, userId, expiresAt, nonce, "");
        }

        public Session(String tenantId, String workspaceId, String type, String userId, long expiresAt) {
            this(tenantId, workspaceId, type, userId, expiresAt, "", "");
        }

        /**
         * The same content, with the namespace where the workspace is reached (set by graal-api, never by the client); a
         * name
         * that is not a DNS-1123 label is ignored (empty = {@code graal.run.namespace}).
         */
        public Session withNamespace(String value) {
            return new Session(tenantId, workspaceId, type, userId, expiresAt, nonce, isNamespace(value) ? value : "");
        }
    }

    /** A DNS-1123 label (the namespace of a workload), like {@code NamespaceUtils.isValidNamespace}. */
    static final java.util.regex.Pattern NAMESPACE = java.util.regex.Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");

    static boolean isNamespace(String value) {
        return value != null && NAMESPACE.matcher(value).matches();
    }

    /**
     * The namespace (2026-10-26) only goes into the signed value if it is set: a session of
     * {@code graal.run.namespace} keeps exactly the old format, which a pod not yet updated verifies.
     */
    public String sign(Purpose purpose, Session session) {
        // Review of 2026-10-26: a `|` in a field would shift the following ones on read (7 fields are allowed).
        for (String field : new String[]{session.tenantId(), session.workspaceId(), session.type(), session.userId(), session.nonce()}) {
            if (field != null && field.indexOf('|') >= 0) {
                throw new IllegalArgumentException("a workspace session field cannot contain '|'");
            }
        }
        String payload = String.join("|", session.tenantId(), session.workspaceId(), session.type(),
                session.userId(), Long.toString(session.expiresAt()), session.nonce());
        if (StringUtils.isNotBlank(session.namespace())) {
            if (!isNamespace(session.namespace())) {
                throw new IllegalArgumentException("a workspace session namespace must be a DNS-1123 label");
            }
            payload = payload + "|" + session.namespace();
        }
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(hmac(prefix(purpose) + payload));
    }

    /** The value signed for {@code purpose}, if its signature is good and it has not expired at {@code now}. */
    public Optional<Session> verify(Purpose purpose, String value, Instant now) {
        if (!enabled() || StringUtils.isBlank(value)) {
            return Optional.empty();
        }
        int dot = value.indexOf('.');
        if (dot <= 0 || dot == value.length() - 1) {
            return Optional.empty();
        }
        try {
            Base64.Decoder b64 = Base64.getUrlDecoder();
            String payload = new String(b64.decode(value.substring(0, dot)), StandardCharsets.UTF_8);
            byte[] signature = b64.decode(value.substring(dot + 1));
            if (!MessageDigest.isEqual(signature, hmac(prefix(purpose) + payload))) {
                return Optional.empty();
            }
            String[] parts = payload.split("\\|", -1);
            if (parts.length != 6 && !(parts.length == 7 && isNamespace(parts[6]))) {
                return Optional.empty();
            }
            Session session = new Session(parts[0], parts[1], parts[2], parts[3], Long.parseLong(parts[4]), parts[5],
                    parts.length == 7 ? parts[6] : "");
            return session.expiresAt() > now.getEpochSecond() ? Optional.of(session) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static String prefix(Purpose purpose) {
        return purpose == Purpose.TICKET ? "ticket:" : "session:";
    }

    private byte[] hmac(String message) {
        if (this.key == null) {
            throw new FeatureDisabledException(FEATURE);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(this.key, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
