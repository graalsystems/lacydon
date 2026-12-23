package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The OAuth modes of an {@code http} connection (ADR 0112): what graal-api computes WITHOUT NETWORK, shared by the
 * launch of a bound run ({@code ConnectionBindings}), the test through a run and the direct probe.
 *
 * <ul>
 *   <li>{@code oauth2-client-credentials}: the token endpoint receives the client secret as is;</li>
 *   <li>{@code oauth2-jwt-bearer}: the token endpoint receives an RS256 JWT assertion (RFC 7523) that graal-api SIGNS
 *       here with the service account key — the key never leaves graal-api, the run only receives the assertion, valid
 *       {@value #ASSERTION_LIFETIME_SECONDS} s (Google's cap).</li>
 * </ul>
 *
 * <p>No method logs or returns in a message the value of a secret, a key or an assertion.</p>
 */
public final class OAuthTokens {

    public static final String CLIENT_CREDENTIALS_GRANT = "client_credentials";
    public static final String JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    /** The duration of the assertion: {@code exp - iat}. Google refuses beyond one hour. */
    public static final long ASSERTION_LIFETIME_SECONDS = 3600;
    public static final int MIN_RSA_BITS = 2048;
    /** A bearer token (RFC 6750 §2.1, {@code b64token}): nothing that breaks a header or a one-line file. */
    public static final Pattern BEARER_TOKEN = Pattern.compile("^[A-Za-z0-9._~+/-]+=*$");
    /** A longer token endpoint response is not read. */
    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** The boundaries of an unencrypted PKCS#8 PEM key, assembled here (a whole literal would pass for a key). */
    private static final String PEM_LABEL = "PRIVATE" + " KEY";
    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN " + PEM_LABEL + "-----\\s*([A-Za-z0-9+/=\\s]+?)\\s*-----END " + PEM_LABEL + "-----");
    private static final Pattern OAUTH_ERROR = Pattern.compile("^[a-z_]{1,64}$");
    /**
     * The issuer ({@code client_email} of a JSON key): the shape of {@code client_id} (printable ASCII without
     * spaces).
     */
    private static final Pattern ISSUER = Pattern.compile("^[\\x21-\\x7E]{1,255}$");

    private OAuthTokens() {
    }

    /** An unusable secret, key or response. The message NEVER carries the value. */
    public static final class InvalidCredentialException extends RuntimeException {
        public InvalidCredentialException(String reason) {
            super(reason);
        }
    }

    /** The signing key of a service account: the key, the issuer ({@code iss}) and the identifier ({@code kid}). */
    public record SigningKey(PrivateKey key, String issuer, String keyId) {
        @Override
        public String toString() {
            return "SigningKey[issuer=" + this.issuer + ", kid=" + this.keyId + "]";
        }
    }

    /** The {@code grant_type} of the connection's mode. */
    public static String grantType(DataConnection c) {
        return DataConnection.OAUTH2_JWT_BEARER.equals(c.getAuthType()) ? JWT_BEARER_GRANT : CLIENT_CREDENTIALS_GRANT;
    }

    /**
     * What the token endpoint will receive as the client's proof: the client secret ({@code client_credentials}), or
     * the assertion signed now ({@code jwt-bearer}).
     */
    public static String credential(DataConnection c, String secret, Instant now) {
        if (secret == null || secret.isEmpty()) {
            throw new InvalidCredentialException("the secret of connection " + c.getId() + " is empty");
        }
        if (DataConnection.OAUTH2_JWT_BEARER.equals(c.getAuthType())) {
            return assertion(c, signingKey(secret, c.getClientId()), now);
        }
        if (secret.indexOf('\n') >= 0 || secret.indexOf('\r') >= 0) {
            throw new InvalidCredentialException("the client secret of connection " + c.getId() + " spans several lines");
        }
        return secret;
    }

    /**
     * The key of a service account: the JSON file that Google hands out ({@code private_key}, {@code client_email},
     * {@code private_key_id}), or a PKCS#8 PEM key alone (then {@code clientId} is the issuer, required). RSA of
     * at least
     * {@value #MIN_RSA_BITS} bits. A {@code clientId} that is set AND differs from the {@code client_email} is
     * refused.
     */
    public static SigningKey signingKey(String secret, String clientId) {
        String pem = secret.strip();
        String issuer = clientId;
        String keyId = null;
        if (pem.startsWith("{")) {
            JsonNode json;
            try {
                json = JSON.readTree(pem);
            } catch (RuntimeException e) {
                throw new InvalidCredentialException("the service account key is neither a JSON key file nor a PEM PKCS#8 key");
            }
            String email = text(json, "client_email");
            if (email != null) {
                if (clientId != null && !clientId.equals(email)) {
                    throw new InvalidCredentialException("client_id " + clientId + " is not the client_email of the service account key");
                }
                issuer = email;
            }
            keyId = text(json, "private_key_id");
            pem = text(json, "private_key");
            if (pem == null) {
                throw new InvalidCredentialException("the service account key file has no private_key");
            }
        }
        java.util.regex.Matcher m = PEM.matcher(pem);
        if (!m.find()) {
            throw new InvalidCredentialException("the private key must be an unencrypted PEM PKCS#8 key (" + PEM_LABEL + ")");
        }
        PrivateKey key;
        try {
            byte[] der = Base64.getMimeDecoder().decode(m.group(1));
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new InvalidCredentialException("the private key is not a readable RSA key");
        }
        if (!(key instanceof RSAPrivateKey rsa) || rsa.getModulus().bitLength() < MIN_RSA_BITS) {
            throw new InvalidCredentialException("the private key must be RSA of " + MIN_RSA_BITS + " bits at least");
        }
        if (issuer == null || issuer.isBlank()) {
            throw new InvalidCredentialException("the issuer of the assertion is unknown: set client_id, or use the JSON key file (client_email)");
        }
        if (!ISSUER.matcher(issuer).matches()) {
            throw new InvalidCredentialException("the client_email of the service account key must be printable ASCII without space, 255 characters at most");
        }
        return new SigningKey(key, issuer, keyId);
    }

    /**
     * The RS256 assertion (RFC 7523 §3): header {@code alg}, {@code typ}, {@code kid}; claims {@code iss},
     * {@code scope}, {@code aud} = {@code token_url}, {@code iat}, {@code exp} = {@code iat} +
     * {@value #ASSERTION_LIFETIME_SECONDS}, {@code sub} if {@code token_subject}.
     */
    public static String assertion(DataConnection c, SigningKey key, Instant now) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "RS256");
        header.put("typ", "JWT");
        if (key.keyId() != null && !key.keyId().isBlank()) {
            header.put("kid", key.keyId());
        }
        long iat = now.getEpochSecond();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", key.issuer());
        if (c.getScope() != null && !c.getScope().isBlank()) {
            claims.put("scope", c.getScope());
        }
        claims.put("aud", c.getTokenUrl());
        claims.put("iat", iat);
        claims.put("exp", iat + ASSERTION_LIFETIME_SECONDS);
        if (c.getTokenSubject() != null && !c.getTokenSubject().isBlank()) {
            claims.put("sub", c.getTokenSubject());
        }
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String signingInput = b64.encodeToString(JSON.writeValueAsBytes(header)) + "." + b64.encodeToString(JSON.writeValueAsBytes(claims));
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key.key());
            signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + b64.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new InvalidCredentialException("the assertion could not be signed (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The {@code application/x-www-form-urlencoded} body of the token request ({@code client_secret_post}). */
    public static String form(DataConnection c, String credential) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", grantType(c));
        if (DataConnection.OAUTH2_JWT_BEARER.equals(c.getAuthType())) {
            form.put("assertion", credential);
        } else {
            form.put("client_id", c.getClientId());
            if (c.getScope() != null && !c.getScope().isBlank()) {
                form.put("scope", c.getScope());
            }
            form.put("client_secret", credential);
        }
        StringBuilder out = new StringBuilder();
        form.forEach((k, v) -> {
            if (!out.isEmpty()) {
                out.append('&');
            }
            out.append(URLEncoder.encode(k, StandardCharsets.UTF_8)).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
        return out.toString();
    }

    /** The bearer token of a 2xx response: {@code access_token} (RFC 6750 shape), {@code token_type} bearer if stated. */
    public static Optional<String> accessToken(byte[] body) {
        JsonNode json;
        try {
            json = JSON.readTree(body);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        String accessToken = text(json, "access_token");
        String type = text(json, "token_type");
        if (accessToken == null || !BEARER_TOKEN.matcher(accessToken).matches() || (type != null && !"bearer".equalsIgnoreCase(type))) {
            return Optional.empty();
        }
        return Optional.of(accessToken);
    }

    /** The OAuth error code of a refusal response ({@code invalid_client}…), filtered; never {@code error_description}. */
    public static Optional<String> error(byte[] body) {
        try {
            String error = text(JSON.readTree(body), "error");
            return error != null && OAUTH_ERROR.matcher(error).matches() ? Optional.of(error) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode json, String field) {
        JsonNode n = json == null ? null : json.get(field);
        return n != null && n.isString() ? n.asString() : null;
    }
}
