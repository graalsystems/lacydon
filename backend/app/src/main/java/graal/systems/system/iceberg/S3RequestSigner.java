package graal.systems.system.iceberg;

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

import org.apache.iceberg.exceptions.ForbiddenException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * The AWS SigV4 signature of an S3 request, made BY graal-api for a run (remote signing of the
 * Iceberg REST protocol, ADR 0029). The warehouse S3 keys never leave graal-api: the run
 * sends the request it wants to make (method, URI, headers), receives the signed headers, and
 * obtains nothing else.
 *
 * <p>Unsigned body ({@code UNSIGNED-PAYLOAD}): the body is never sent to the signer, and
 * S3 (Ceph RGW, SeaweedFS, AWS) accepts it. The scope of what gets signed is decided BEFOREHAND, by
 * {@link IcebergRestHandler} (tenant's bucket and prefix).</p>
 */
final class S3RequestSigner {

    static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    /**
     * The only alphabet of a signed header name (review of 2026-10-20): the name goes as is into the
     * canonical request ({@code name:value\n}); a {@code :}, a blank or a line break there would forge
     * other lines. The prefix allowlist ({@code x-amz-checksum-*}) would have let it through.
     */
    private static final Pattern SIGNED_HEADER_NAME = Pattern.compile("[a-z0-9-]+");
    /** The only value of {@code x-amz-te} that the AWS SDK for Java v2 sets (GetObject), the only one signed. */
    static final String TE_APPEND_MD5 = "append-md5";

    private final String accessKey;
    private final String secretKey;

    private final String sessionToken;

    S3RequestSigner(String accessKey, String secretKey) {
        this(accessKey, secretKey, null);
    }

    /** @param sessionToken token of the tenant's STS credentials (signed and returned), or {@code null} */
    S3RequestSigner(String accessKey, String secretKey, String sessionToken) {
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.sessionToken = sessionToken;
    }

    /** The headers to add to the request: {@code Authorization}, {@code x-amz-date}, {@code x-amz-content-sha256}. */
    Map<String, String> sign(String method, URI uri, Map<String, List<String>> clientHeaders, String region, Instant now) {
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = DATE_STAMP.format(now);

        // Signed headers: host, those of an ALLOWLIST (security review of 2026-10-02), and the two
        // we set. Signing all the client's x-amz-* allowed x-amz-copy-source (copy of another tenant's
        // key), x-amz-acl, x-amz-grant-*: the handler's guard refuses them, and this
        // filter guarantees that no other header ever enters a signature.
        TreeMap<String, String> signed = new TreeMap<>();
        signed.put("host", host(uri));
        String m = method.toUpperCase(Locale.ROOT);
        clientHeaders.forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (signable(lower) && values != null && !values.isEmpty()) {
                if (!SIGNED_HEADER_NAME.matcher(lower).matches()) {
                    throw new ForbiddenException("Refusing to sign a header whose name is not [a-z0-9-]");
                }
                String value = String.join(",", values).trim().replaceAll("\\s+", " ");
                if (lower.equals("x-amz-te") && !(TE_APPEND_MD5.equals(value) && (m.equals("GET") || m.equals("HEAD")))) {
                    throw new ForbiddenException("Refusing to sign x-amz-te other than %s on a GET or HEAD", TE_APPEND_MD5);
                }
                signed.put(lower, value);
            }
        });
        signed.put("x-amz-content-sha256", UNSIGNED_PAYLOAD);
        signed.put("x-amz-date", amzDate);
        if (this.sessionToken != null && !this.sessionToken.isBlank()) {
            signed.put("x-amz-security-token", this.sessionToken);
        }

        StringBuilder canonicalHeaders = new StringBuilder();
        signed.forEach((k, v) -> canonicalHeaders.append(k).append(':').append(v).append('\n'));
        String signedHeaders = String.join(";", signed.keySet());

        String canonicalRequest = m + '\n'
                + canonicalUri(uri) + '\n'
                + canonicalQuery(uri.getRawQuery()) + '\n'
                + canonicalHeaders + '\n'
                + signedHeaders + '\n'
                + UNSIGNED_PAYLOAD;

        String scope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n" + hex(sha256(canonicalRequest));
        byte[] key = hmac(hmac(hmac(hmac(("AWS4" + this.secretKey).getBytes(StandardCharsets.UTF_8), dateStamp), region), "s3"), "aws4_request");
        String signature = hex(hmac(key, stringToSign));

        Map<String, String> out = new LinkedHashMap<>();
        out.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + this.accessKey + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        out.put("x-amz-date", amzDate);
        out.put("x-amz-content-sha256", UNSIGNED_PAYLOAD);
        if (this.sessionToken != null && !this.sessionToken.isBlank()) {
            out.put("x-amz-security-token", this.sessionToken);
        }
        return out;
    }

    /**
     * The only client headers that enter a signature. {@code x-amz-te} (2026-10-19, lot 0 of the
     * catalog): the AWS SDK for Java v2 sets it on every GetObject ({@code append-md5}, checksum
     * at the end of the response); left unsigned, S3 refuses the read (SeaweedFS: 403
     * SignatureDoesNotMatch, measured on k3d with Spark and Iceberg 1.11.0 — writes went through,
     * all Spark reads failed). It only affects the shape of the response — and only
     * with value {@value #TE_APPEND_MD5} on a GET or a HEAD: any other value, or another
     * method, is refused by {@link #sign} (403). So is a signed name outside {@code [a-z0-9-]}.
     */
    static boolean signable(String lower) {
        return lower.equals("range") || lower.equals("content-type") || lower.equals("content-md5")
                || lower.startsWith("x-amz-checksum-") || lower.equals("x-amz-sdk-checksum-algorithm")
                || lower.equals("x-amz-te");
    }

    static String host(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port < 0 || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return uri.getHost() + (defaultPort ? "" : ":" + port);
    }

    /** S3: the path as sent (already encoded by the client), without normalization. */
    static String canonicalUri(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isEmpty() ? "/" : path;
    }

    static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> params = new ArrayList<>();
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            String k = eq < 0 ? part : part.substring(0, eq);
            String v = eq < 0 ? "" : part.substring(eq + 1);
            params.add(new String[]{encode(decode(k)), encode(decode(v))});
        }
        params.sort(Comparator.<String[], String>comparing(p -> p[0]).thenComparing(p -> p[1]));
        StringJoiner joiner = new StringJoiner("&");
        params.forEach(p -> joiner.add(p[0] + "=" + p[1]));
        return joiner.toString();
    }

    private static String decode(String s) {
        return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    /** AWS RFC 3986 encoding: everything except A-Z a-z 0-9 - _ . ~ */
    static String encode(String s) {
        StringBuilder b = new StringBuilder();
        for (byte by : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (by & 0xff);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~') {
                b.append(c);
            } else {
                b.append('%').append(String.format("%02X", by & 0xff));
            }
        }
        return b.toString();
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
