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
 * Les modes OAuth d'une connexion {@code http} (ADR 0112) : ce que graal-api calcule SANS RÉSEAU, partagé par le
 * lancement d'un run lié ({@code ConnectionBindings}), le test par un run et la sonde directe.
 *
 * <ul>
 *   <li>{@code oauth2-client-credentials} : le point de jeton reçoit le secret client tel quel ;</li>
 *   <li>{@code oauth2-jwt-bearer} : le point de jeton reçoit une assertion JWT RS256 (RFC 7523) que graal-api SIGNE ici
 *       avec la clé du compte de service — la clé ne quitte jamais graal-api, le run ne reçoit que l'assertion, valable
 *       {@value #ASSERTION_LIFETIME_SECONDS} s (le plafond de Google).</li>
 * </ul>
 *
 * <p>Aucune méthode ne journalise ni ne rend dans un message la valeur d'un secret, d'une clé ou d'une assertion.</p>
 */
public final class OAuthTokens {

    public static final String CLIENT_CREDENTIALS_GRANT = "client_credentials";
    public static final String JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer";
    /** La durée de l'assertion : {@code exp - iat}. Google refuse au-delà d'une heure. */
    public static final long ASSERTION_LIFETIME_SECONDS = 3600;
    public static final int MIN_RSA_BITS = 2048;
    /** Un jeton porteur (RFC 6750 §2.1, {@code b64token}) : rien qui casse un en-tête ou un fichier d'une ligne. */
    public static final Pattern BEARER_TOKEN = Pattern.compile("^[A-Za-z0-9._~+/-]+=*$");
    /** Une réponse de point de jeton plus longue n'est pas lue. */
    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Les bornes d'une clé PEM PKCS#8 non chiffrée, assemblées ici (un littéral entier passerait pour une clé). */
    private static final String PEM_LABEL = "PRIVATE" + " KEY";
    private static final Pattern PEM = Pattern.compile(
            "-----BEGIN " + PEM_LABEL + "-----\\s*([A-Za-z0-9+/=\\s]+?)\\s*-----END " + PEM_LABEL + "-----");
    private static final Pattern OAUTH_ERROR = Pattern.compile("^[a-z_]{1,64}$");
    /** L'émetteur ({@code client_email} d'une clé JSON) : la forme de {@code client_id} (ASCII imprimable sans espace). */
    private static final Pattern ISSUER = Pattern.compile("^[\\x21-\\x7E]{1,255}$");

    private OAuthTokens() {
    }

    /** Un secret, une clé ou une réponse inutilisable. Le message ne porte JAMAIS la valeur. */
    public static final class InvalidCredentialException extends RuntimeException {
        public InvalidCredentialException(String reason) {
            super(reason);
        }
    }

    /** La clé de signature d'un compte de service : la clé, l'émetteur ({@code iss}) et l'identifiant ({@code kid}). */
    public record SigningKey(PrivateKey key, String issuer, String keyId) {
        @Override
        public String toString() {
            return "SigningKey[issuer=" + this.issuer + ", kid=" + this.keyId + "]";
        }
    }

    /** Le {@code grant_type} du mode de la connexion. */
    public static String grantType(DataConnection c) {
        return DataConnection.OAUTH2_JWT_BEARER.equals(c.getAuthType()) ? JWT_BEARER_GRANT : CLIENT_CREDENTIALS_GRANT;
    }

    /**
     * Ce que le point de jeton recevra comme preuve du client : le secret client ({@code client_credentials}), ou
     * l'assertion signée maintenant ({@code jwt-bearer}).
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
     * La clé d'un compte de service : le fichier JSON que Google remet ({@code private_key}, {@code client_email},
     * {@code private_key_id}), ou une clé PEM PKCS#8 seule (alors {@code clientId} est l'émetteur, exigé). RSA de
     * {@value #MIN_RSA_BITS} bits au moins. Un {@code clientId} posé ET différent du {@code client_email} est refusé.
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
     * L'assertion RS256 (RFC 7523 §3) : en-tête {@code alg}, {@code typ}, {@code kid} ; revendications {@code iss},
     * {@code scope}, {@code aud} = {@code token_url}, {@code iat}, {@code exp} = {@code iat} + {@value #ASSERTION_LIFETIME_SECONDS},
     * {@code sub} si {@code token_subject}.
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

    /** Le corps {@code application/x-www-form-urlencoded} de la requête de jeton ({@code client_secret_post}). */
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

    /** Le jeton porteur d'une réponse 2xx : {@code access_token} (forme RFC 6750), {@code token_type} porteur s'il est dit. */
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

    /** Le code d'erreur OAuth d'une réponse de refus ({@code invalid_client}…), filtré ; jamais {@code error_description}. */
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
