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
 * Les secrets DÉRIVÉS des espaces de travail (ADR 0028), d'une seule clé :
 * {@code platform.workspace.proxy-cookie-secret} ({@code GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET}).
 *
 * <ul>
 *   <li>{@link #toolCredential} : l'identifiant que l'outil de l'espace attend (jeton Jupyter,
 *       {@code HASHED_PASSWORD} de code-server). Dérivé, jamais stocké : le gabarit le pose dans le
 *       pod, le relais de graal-api le recalcule et l'injecte à chaque requête.</li>
 *   <li>{@link #sign} / {@link #verify} avec {@link Purpose#TICKET} : le ticket à usage unique (60 s)
 *       que la console échange contre le cookie, sur l'hôte de l'espace ;</li>
 *   <li>avec {@link Purpose#SESSION} : le cookie {@code graal_ws} de l'hôte de l'espace.</li>
 * </ul>
 * <p>Un préfixe par usage ({@code tool:}, {@code ticket:}, {@code session:}) : une valeur signée pour
 * l'un ne vaut jamais pour l'autre. Sans clé, ou avec une clé de moins de {@value #MIN_KEY_BYTES}
 * octets, les espaces de travail répondent 501 {@code feature_disabled}. Déclarée par
 * {@code CoreBeans}.</p>
 */
@Slf4j
public class WorkspaceKeys {

    public static final String FEATURE = "workspace-proxy";
    static final int MIN_KEY_BYTES = 16;

    /** Ce que signe une valeur : un ticket ne vaut pas une session, et inversement. */
    public enum Purpose {
        TICKET, SESSION
    }

    private final byte[] key;

    public WorkspaceKeys(String secret) {
        byte[] bytes = StringUtils.isBlank(secret) ? null : secret.trim().getBytes(StandardCharsets.UTF_8);
        if (bytes != null && bytes.length < MIN_KEY_BYTES) {
            log.error("platform.workspace.proxy-cookie-secret fait {} octets (minimum {}) : espaces de travail COUPÉS (501)",
                    bytes.length, MIN_KEY_BYTES);
            bytes = null;
        }
        this.key = bytes;
    }

    public boolean enabled() {
        return this.key != null;
    }

    /** L'identifiant de l'outil {@code type} pour l'espace {@code workspaceId} : 64 caractères hexadécimaux. */
    public String toolCredential(String type, String workspaceId) {
        return HexFormat.of().formatHex(hmac("tool:" + type + ":" + workspaceId));
    }

    /**
     * Le contenu signé : qui, sur quel espace, de quel type, jusqu'à quand. {@code nonce} rend un
     * ticket unique (consommé une fois) ; vide pour une session.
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
         * Le même contenu, avec le namespace où joindre l'espace (posé par graal-api, jamais par le client) ; un nom qui
         * n'est pas un label DNS-1123 est ignoré (vide = {@code graal.run.namespace}).
         */
        public Session withNamespace(String value) {
            return new Session(tenantId, workspaceId, type, userId, expiresAt, nonce, isNamespace(value) ? value : "");
        }
    }

    /** Un label DNS-1123 (le namespace d'une charge), comme {@code NamespaceUtils.isValidNamespace}. */
    static final java.util.regex.Pattern NAMESPACE = java.util.regex.Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");

    static boolean isNamespace(String value) {
        return value != null && NAMESPACE.matcher(value).matches();
    }

    /**
     * Le namespace (2026-10-26) n'entre dans la valeur signée que s'il est posé : une session de
     * {@code graal.run.namespace} garde exactement l'ancien format, qu'un pod pas encore mis à jour vérifie.
     */
    public String sign(Purpose purpose, Session session) {
        // Revue du 2026-10-26 : un `|` dans un champ décalerait les suivants à la lecture (7 champs sont admis).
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

    /** La valeur signée pour {@code purpose}, si sa signature est bonne et qu'elle n'a pas expiré à {@code now}. */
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
