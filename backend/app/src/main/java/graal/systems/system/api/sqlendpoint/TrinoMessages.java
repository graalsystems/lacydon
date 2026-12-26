package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What this endpoint writes in the words of the protocol: statistics, errors, and a failed answer of its own. */
final class TrinoMessages {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static final String DENIED = "Access Denied: you may not do this, or there is no such table for you";
    /** The engine's own number of a refused permission. */
    private static final int PERMISSION_DENIED = 4;

    /** A person reads a few lines; the engine repeats what a query holds, which may be a million characters. */
    static final int MAX_SAID = 2_000;
    /** Without a way back: the time it takes grows with the length of the text, no faster. */
    private static final Pattern WORD = Pattern.compile("[^\\s\"'`(),;<>{}|]++");
    /** The dot of the end of a sentence is not one of the address. */
    private static final Pattern IPV4 = Pattern.compile("(?<![0-9])(?<![0-9]\\.)[0-9]{1,3}(?:\\.[0-9]{1,3}){3}(?![0-9]|\\.[0-9])");
    /** Between brackets, with or without a port, or alone. */
    private static final Pattern IPV6 = Pattern.compile("(?:^|[\\[/=])[0-9A-Fa-f:.]*+(?:%[0-9A-Za-z]++)?+(?:$|])");
    /** A name and a port: {@code minio.storage:9000}, or {@code minio:9000}. A time of day and a position are only digits. */
    private static final Pattern HOST = Pattern.compile("(?:[A-Za-z0-9-]++\\.)++[A-Za-z][A-Za-z0-9-]*+:[0-9]{2,5}(?![0-9])"
            + "|[A-Za-z][A-Za-z0-9-]*+:[0-9]{4,5}(?![0-9])");

    private TrinoMessages() {
    }

    /**
     * Only where the query is. Every figure is zero: rows and bytes read count those the reader may not see, and fall to
     * nothing above their highest value.
     */
    static ObjectNode stats(JsonNode engine) {
        return stats(engine.path("state").asString("QUEUED"), engine.path("queued").asBoolean(false),
                engine.path("scheduled").asBoolean(false), engine.path("elapsedTimeMillis").asLong(0));
    }

    private static ObjectNode stats(String state, boolean queued, boolean scheduled, long elapsed) {
        ObjectNode out = JSON.createObjectNode().put("state", state).put("queued", queued).put("scheduled", scheduled);
        for (String figure : new String[]{"nodes", "totalSplits", "queuedSplits", "runningSplits", "completedSplits",
                "planningTimeMillis", "analysisTimeMillis", "cpuTimeMillis", "wallTimeMillis", "queuedTimeMillis",
                "finishingTimeMillis", "physicalInputTimeMillis", "processedRows", "processedBytes", "physicalInputBytes",
                "physicalWrittenBytes", "internalNetworkInputBytes", "peakMemoryBytes", "spilledBytes"}) {
            out.put(figure, 0);
        }
        return out.put("elapsedTimeMillis", elapsed);
    }

    static ObjectNode error(JsonNode engine) {
        String type = engine.path("errorType").asString("INTERNAL_ERROR");
        String name = engine.path("errorName").asString("GENERIC_INTERNAL_ERROR");
        String said = engine.path("message").asString("");
        // One object for a refusal, even one told in the middle of a sentence, and for what is not there, position
        // included: two answers would say which tables exist, as the console takes care not to (ADR 0131). The log keeps
        // the engine's own name.
        if (refused(engine) || said.contains("Access Denied") || "TABLE_NOT_FOUND".equals(name) || "SCHEMA_NOT_FOUND".equals(name)) {
            return failure(PERMISSION_DENIED, "PERMISSION_DENIED", "USER_ERROR", DENIED);
        }
        String message;
        if (said.contains("OPA ") || said.contains("policy server") || said.toLowerCase(Locale.ROOT).contains("row filter")
                || said.toLowerCase(Locale.ROOT).contains("column mask")) {
            message = "the access rules did not answer: retry, and restart the data warehouse if it lasts";
        } else if ("USER_ERROR".equals(type)) {
            message = withoutAddresses(said);
        } else {
            message = "the engine could not run this query (" + name + ")";
        }
        ObjectNode out = failure(engine.path("errorCode").asInt(65536), name, type, message);
        JsonNode location = engine.path("errorLocation");
        if (location.isObject()) {
            out.putObject("errorLocation").put("lineNumber", location.path("lineNumber").asInt(1))
                    .put("columnNumber", location.path("columnNumber").asInt(1));
        }
        return out;
    }

    /** Whether the engine itself refused: a right, not a missing table and not a broken query. */
    static boolean refused(JsonNode engine) {
        return "PERMISSION_DENIED".equals(engine.path("errorName").asString(""))
                || engine.path("message").asString("").startsWith("Access Denied");
    }

    /** Any address, and any name of the cluster: none of the engine's business leaves in a sentence. */
    static String withoutAddresses(String said) {
        String kept = said;
        if (said.length() > MAX_SAID) {
            // Between two words: half an address would not be recognized.
            kept = said.substring(0, Math.max(0, said.lastIndexOf(' ', MAX_SAID))) + " \u2026";
        }
        return WORD.matcher(kept).replaceAll(word -> isAddress(word.group()) ? "[address]" : Matcher.quoteReplacement(word.group()));
    }

    private static boolean isAddress(String word) {
        return word.contains("://") || word.toLowerCase(Locale.ROOT).contains(".svc") || IPV4.matcher(word).find()
                || HOST.matcher(word).find() || isIpv6(word);
    }

    /** Eight groups, or fewer around a {@code ::}: a time of day has neither. */
    private static boolean isIpv6(String word) {
        Matcher found = IPV6.matcher(word);
        while (found.find()) {
            String address = found.group();
            if (address.contains("::") && address.length() > 2 || address.chars().filter(c -> c == ':').count() == 7) {
                return true;
            }
        }
        return false;
    }

    private static ObjectNode failure(int code, String name, String type, String message) {
        ObjectNode out = JSON.createObjectNode().put("message", message).put("errorCode", code).put("errorName", name)
                .put("errorType", type);
        ObjectNode failure = out.putObject("failureInfo").put("type", "io.trino.spi.TrinoException").put("message", message);
        failure.putArray("suppressed");
        failure.putArray("stack");
        return out;
    }

    /**
     * A query that fails before, or without, the engine: the form every client shows as an error of the query, where an
     * HTTP status would be retried or shown as a broken server.
     */
    static ObjectNode failed(String queryId, String publicOrigin, String errorName, String message) {
        ObjectNode out = JSON.createObjectNode().put("id", queryId).put("infoUri", publicOrigin + "/ui/query.html");
        out.set("stats", stats("FAILED", false, false, 0));
        out.set("error", failure("PERMISSION_DENIED".equals(errorName) ? PERMISSION_DENIED : 1, errorName, "USER_ERROR", message));
        out.putArray("warnings");
        return out;
    }
}
