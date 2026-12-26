package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import io.airlift.compress.zstd.ZstdDecompressor;
import org.springframework.http.HttpHeaders;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/**
 * The headers of the protocol, both ways, by an allow-list (ADR 0139). Nothing a client writes says who it is: the
 * user of the session, its source and its properties are written by graal-api only.
 */
final class TrinoHeaders {

    static final String PREFIX = "X-Trino-";
    static final String USER = "X-Trino-User";
    static final String SOURCE = "X-Trino-Source";
    static final String SESSION = "X-Trino-Session";
    static final String PREPARED = "X-Trino-Prepared-Statement";
    static final String TRANSACTION = "X-Trino-Transaction-Id";
    static final String CAPABILITIES = "X-Trino-Client-Capabilities";
    static final String CATALOG = "X-Trino-Catalog";
    static final String SCHEMA = "X-Trino-Schema";

    /** What the engine writes when a long prepared statement is compressed; the client sends it back as it is. */
    private static final String ZSTD = "$zstd:";
    /** Out of the 8 KB a server accepts for all the headers of a request by default. */
    static final int MAX_PREPARED_HEADER = 6 * 1024;
    static final int MAX_PREPARED = 100;
    private static final int MAX_CLIENT_INFO = 1_000;

    /** The client header, and what its value may look like; anything else is dropped. */
    private static final Map<String, Pattern> FORWARDED = Map.of(
            CATALOG, Pattern.compile("[A-Za-z0-9_]{1,128}"),
            SCHEMA, Pattern.compile("[A-Za-z0-9_]{1,128}"),
            "X-Trino-Time-Zone", Pattern.compile("[A-Za-z0-9_+\\-/:]{1,64}"),
            "X-Trino-Language", Pattern.compile("[A-Za-z0-9-]{1,35}"),
            "X-Trino-Client-Info", Pattern.compile("[ -~]{0," + MAX_CLIENT_INFO + "}"));

    /** Capabilities that change how a value is written, nothing else. */
    private static final Set<String> CAPABILITIES_KEPT = Set.of("PARAMETRIC_DATETIME");

    /** The headers of an answer of the engine a client receives. */
    private static final List<String> ANSWERED = List.of("X-Trino-Set-Catalog", "X-Trino-Set-Schema",
            "X-Trino-Added-Prepare", "X-Trino-Deallocated-Prepare");

    private TrinoHeaders() {
    }

    /**
     * The prepared statements the client declares, by name, decoded as the engine decodes them: what is judged here is
     * what the engine runs, since it receives them written again from this map ({@link #toEngine}).
     */
    static Map<String, String> prepared(HttpHeaders headers) {
        Map<String, String> out = new LinkedHashMap<>();
        int length = 0;
        for (String header : headers.getOrEmpty(PREPARED)) {
            for (String element : header.split(",")) {
                element = element.strip();
                if (element.isEmpty()) {
                    continue;
                }
                int equals = element.indexOf('=');
                if (equals <= 0) {
                    throw new BiSqlClassifier.Refused("a prepared statement is not written as name=statement");
                }
                String name = decode(element.substring(0, equals));
                String sql = decode(element.substring(equals + 1));
                if (sql.startsWith(ZSTD)) {
                    sql = decompress(sql.substring(ZSTD.length()), BiSqlClassifier.MAX_LENGTH - length);
                }
                length += sql.length();
                if (length > BiSqlClassifier.MAX_LENGTH) {
                    throw tooLong();
                }
                if (out.put(name, sql) != null || out.size() > MAX_PREPARED) {
                    throw new BiSqlClassifier.Refused("too many prepared statements, or one name twice");
                }
            }
        }
        return out;
    }

    /**
     * Whether a client would now hold more prepared statements than a request can carry: it sends all of them with every
     * statement, and a server drops a request whose headers are too long without a word of the protocol.
     */
    static boolean tooLongToPrepare(HttpHeaders client, HttpHeaders answer) {
        List<String> added = answer.getOrEmpty("X-Trino-Added-Prepare");
        if (added.isEmpty()) {
            return false;
        }
        int held = 0;
        for (String value : client.getOrEmpty(PREPARED)) {
            held += value.length();
        }
        for (String value : added) {
            held += value.length();
        }
        return held > MAX_PREPARED_HEADER;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BiSqlClassifier.Refused("a prepared statement is not well encoded");
        }
    }

    /** A hundred statements of 100,000 characters each fit, compressed, in the headers of one request. */
    private static BiSqlClassifier.Refused tooLong() {
        return new BiSqlClassifier.Refused("the prepared statements exceed " + BiSqlClassifier.MAX_LENGTH + " characters together");
    }

    /** @param room the characters that this statement may have */
    private static String decompress(String encoded, int room) {
        try {
            byte[] compressed = Base64.getUrlDecoder().decode(encoded);
            // What it says it holds, as the engine does; the decompressor refuses to write more.
            long size = ZstdDecompressor.getDecompressedSize(compressed, 0, compressed.length);
            if (size > room * 4L) {
                throw tooLong();
            }
            byte[] out = new byte[Math.toIntExact(size)];
            int length = new ZstdDecompressor().decompress(compressed, 0, compressed.length, out, 0, out.length);
            return new String(out, 0, length, StandardCharsets.UTF_8);
        } catch (BiSqlClassifier.Refused e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BiSqlClassifier.Refused("a compressed prepared statement cannot be read");
        }
    }

    /** The headers of the request to the engine, from nothing: only what is listed is taken from the client. */
    static HttpHeaders toEngine(HttpHeaders client, Map<String, String> prepared, String sessionUser, String sessionProperties) {
        String transaction = client.getFirst(TRANSACTION);
        if (transaction != null && !"NONE".equalsIgnoreCase(transaction)) {
            throw new BiSqlClassifier.Refused("transactions are not supported: use autocommit");
        }
        HttpHeaders out = new HttpHeaders();
        FORWARDED.forEach((name, shape) -> {
            String value = client.getFirst(name);
            if (value != null && shape.matcher(value).matches()) {
                out.set(name, value);
            }
        });
        String capabilities = client.getFirst(CAPABILITIES);
        if (capabilities != null) {
            String kept = String.join(",", Arrays.stream(capabilities.split(",")).map(String::strip)
                    .filter(CAPABILITIES_KEPT::contains).toList());
            if (!kept.isEmpty()) {
                out.set(CAPABILITIES, kept);
            }
        }
        if (!prepared.isEmpty()) {
            StringJoiner joined = new StringJoiner(",");
            prepared.forEach((name, sql) -> joined.add(URLEncoder.encode(name, StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(sql, StandardCharsets.UTF_8)));
            out.set(PREPARED, joined.toString());
        }
        out.set(USER, sessionUser);
        out.set(SOURCE, "graal-bi");
        out.set(SESSION, sessionProperties);
        return out;
    }

    static void fromEngine(HttpHeaders engine, HttpHeaders client) {
        ANSWERED.forEach(name -> engine.getOrEmpty(name).forEach(value -> client.add(name, value)));
    }
}
