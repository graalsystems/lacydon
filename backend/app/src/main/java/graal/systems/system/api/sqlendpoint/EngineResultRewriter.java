package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamWriteConstraints;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.async.ByteArrayFeeder;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A page of the engine as it goes to a client, rewritten as its bytes pass: only the chunk in hand is held, plus the row
 * being read. Kept by an allow-list. The addresses of the engine become those of the endpoint; the figures of the
 * statistics, which count rows hidden from the reader, become zeros; an error keeps what a person needs and nothing of
 * the engine's insides.
 *
 * <p>A page that cannot go on is ended, not broken: once a client has begun to read a page it does not ask for it again,
 * and shows a connection that breaks as a server that is broken. So a row leaves whole, and the address of the next page
 * leaves last: an interrupted page has none, whoever reads it knows the query is over, and why.
 */
final class EngineResultRewriter {

    /** The path of a page on the engine. Nothing encoded, no dot, no semicolon: what matches is what is relayed. */
    static final Pattern PAGE = Pattern.compile("/v1/statement/(?:queued|executing|executing/partialCancel)"
            + "/(\\d{8}_\\d{6}_\\d{5}_[a-z0-9]{5})(?:/\\d{1,9})?/[A-Za-z0-9]{1,128}/\\d{1,18}");

    /** In bytes. A row is held while it is read: one of a hundred million characters would take the memory of everybody. */
    static final int MAX_ROW = 2_000_000;
    /** Of the arrays, maps and rows of a value, one in another. */
    static final int MAX_DEPTH = 500;
    /** Of a sentence of the engine, held to be judged; far more than what a person is shown. */
    static final int MAX_WORDS = 20_000;

    /** The page holds something this endpoint does not carry. */
    static final class TooLarge extends RuntimeException {
        private TooLarge() {
            super("the engine answered with a row, or a message, of more than " + MAX_ROW / 1_000_000 + " MB or nested more than "
                    + MAX_DEPTH + " deep, which this endpoint does not carry: read fewer columns, or shorten their values in the "
                    + "query, for example with substr", null, false, false);
        }
    }

    /**
     * The keys of a map are names in JSON, and a name is a value here: as long as one, never the same twice. So a name is not
     * kept in the parser's table of names, which outlives the page and is copied whole when a long one enters it.
     */
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_ROW).maxNameLength(MAX_ROW)
                    .maxNestingDepth(MAX_DEPTH).build())
            .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(MAX_DEPTH).build()).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> COPIED = Set.of("id", "columns", "data", "warnings", "updateType", "updateCount");
    private static final byte[] NOTHING = new byte[0];

    private enum Mode {
        COPY, SKIP, CAPTURE
    }

    private final String publicOrigin;
    private final JsonParser parser = FACTORY.createNonBlockingByteArrayParser(ObjectReadContext.empty());
    private final ByteArrayFeeder feeder = (ByteArrayFeeder) this.parser.nonBlockingInputFeeder();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
    private final JsonGenerator generator = FACTORY.createGenerator(ObjectWriteContext.empty(), this.out);

    private ByteArrayOutputStream captured;
    private JsonGenerator capture;
    private Mode mode = Mode.COPY;
    private String field;
    private int depth;
    private boolean complete;
    private boolean stopped;

    /** Of what is written, what can leave: up to the end of the last field, or of the last element of a list. */
    private int whole;
    private boolean inList;
    private final Set<String> written = new HashSet<>();

    private String queryId;
    private String nextPath;
    private String errorName;
    private boolean refused;

    EngineResultRewriter(String publicOrigin) {
        this.publicOrigin = publicOrigin;
    }

    /** The bytes of the engine; returns what can be written to the client already. */
    byte[] feed(byte[] chunk) {
        this.feeder.feedInput(chunk, 0, chunk.length);
        drain();
        if (this.out.size() - this.whole > MAX_ROW) {
            throw new TooLarge();
        }
        return leaving();
    }

    /** The end of the answer; fails if it was not one whole page. */
    byte[] finish() {
        this.feeder.endOfInput();
        drain();
        if (!this.complete) {
            throw new IllegalStateException("the engine's answer is cut short");
        }
        return leaving();
    }

    /** Ends, with an error, a page that cannot go on: its whole rows stay, the unfinished one is dropped. */
    byte[] stop(String queryId, String errorName, String message) {
        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        rest.writeBytes(leaving());
        if (!this.complete) {
            this.stopped = true;
            ObjectNode missing = TrinoMessages.failed(queryId, this.publicOrigin, errorName, message);
            missing.remove(this.written);
            String end = missing.toString();
            if (!this.written.isEmpty()) {
                end = (this.inList ? "]" : "") + (missing.isEmpty() ? "" : ",") + end.substring(1);
            }
            rest.writeBytes(end.getBytes(StandardCharsets.UTF_8));
            this.nextPath = null;
            this.errorName = missing.has("error") ? errorName : this.errorName;
        }
        return rest.toByteArray();
    }

    String queryId() {
        return this.queryId;
    }

    /** {@code null} once the query is over. */
    String nextPath() {
        return this.nextPath;
    }

    String errorName() {
        return this.errorName;
    }

    /** Whether the engine's own error in this page refuses a right. */
    boolean refused() {
        return this.refused;
    }

    /** Whether this page was ended before its end: its query is cancelled, and the engine has nothing more to say of it. */
    boolean stopped() {
        return this.stopped;
    }

    /** What is written up to here can leave: the field is over, or {@code inList}, one of its elements. */
    private void settled(boolean inList) {
        this.generator.flush();
        this.whole = this.out.size();
        this.inList = inList;
        this.written.add(this.field);
    }

    private byte[] leaving() {
        if (this.whole == 0) {
            return NOTHING;
        }
        byte[] all = this.out.toByteArray();
        this.out.reset();
        this.out.write(all, this.whole, all.length - this.whole);
        byte[] leaving = Arrays.copyOf(all, this.whole);
        this.whole = 0;
        return leaving;
    }

    private void drain() {
        JsonToken token;
        try {
            while ((token = this.parser.nextToken()) != null && token != JsonToken.NOT_AVAILABLE) {
                accept(token);
            }
        } catch (StreamConstraintsException e) {
            throw new TooLarge();
        }
    }

    private void accept(JsonToken token) {
        if (this.depth == 0) {
            if (this.complete || token != JsonToken.START_OBJECT) {
                throw new IllegalStateException("the engine's answer is not one object");
            }
            this.depth = 1;
            this.generator.writeStartObject();
            return;
        }
        if (this.depth == 1 && this.field == null) {
            if (token == JsonToken.END_OBJECT) {
                this.depth = 0;
                this.complete = true;
                if (this.nextPath != null) {
                    this.generator.writeName("nextUri");
                    this.generator.writeString(this.publicOrigin + this.nextPath);
                }
                this.generator.writeEndObject();
                settled(false);
                return;
            }
            this.field = this.parser.currentName();
            this.mode = switch (this.field) {
                case "stats", "error" -> Mode.CAPTURE;
                case "nextUri", "infoUri", "partialCancelUri" -> Mode.COPY;
                default -> COPIED.contains(this.field) ? Mode.COPY : Mode.SKIP;
            };
            if (this.mode == Mode.CAPTURE) {
                this.captured = new ByteArrayOutputStream();
                this.capture = FACTORY.createGenerator(ObjectWriteContext.empty(), this.captured);
            }
            return;
        }
        if (this.depth == 1 && token.isScalarValue()) {
            if (scalar(token)) {
                settled(false);
            }
            this.field = null;
            return;
        }
        if (this.depth == 1 && "data".equals(this.field) && token != JsonToken.START_ARRAY) {
            // Spooled results: segments to fetch from storage. They are never asked for.
            throw new IllegalStateException("the engine's answer carries its data another way");
        }
        if (this.depth == 1 && this.mode == Mode.COPY) {
            this.generator.writeName(this.field);
        }
        if (token.isStructStart()) {
            this.depth++;
        } else if (token.isStructEnd()) {
            this.depth--;
        }
        switch (this.mode) {
            case COPY -> this.generator.copyCurrentEventExact(this.parser);
            case CAPTURE -> capture(token);
            case SKIP -> {
            }
        }
        if (this.depth == 2 && token.isStructEnd() && this.mode == Mode.COPY) {
            settled(true);
        }
        if (this.depth == 1 && token.isStructEnd()) {
            if (this.mode == Mode.CAPTURE) {
                captured();
            }
            if (this.mode != Mode.SKIP) {
                settled(false);
            }
            this.field = null;
        }
    }

    /** An error repeats its message, which may hold a value of the query, once for each of its causes. */
    private void capture(JsonToken token) {
        if (token == JsonToken.VALUE_STRING && this.parser.getStringLength() > MAX_WORDS) {
            this.capture.writeString(this.parser.getString().substring(0, MAX_WORDS));
        } else {
            this.capture.copyCurrentEventExact(this.parser);
        }
    }

    /** A value of the page itself. {@code true} if it was written. */
    private boolean scalar(JsonToken token) {
        switch (this.field) {
            case "nextUri" -> {
                this.nextPath = pageOf(this.parser.getString());
                return false;
            }
            case "partialCancelUri" -> {
                this.generator.writeName(this.field);
                this.generator.writeString(this.publicOrigin + pageOf(this.parser.getString()));
            }
            // The web UI of the engine: there is none here, and its address must not be that of the engine.
            case "infoUri" -> {
                this.generator.writeName(this.field);
                this.generator.writeString(this.publicOrigin + "/ui/query.html");
            }
            default -> {
                if (this.mode != Mode.COPY) {
                    return false;
                }
                if ("id".equals(this.field) && token == JsonToken.VALUE_STRING) {
                    this.queryId = this.parser.getString();
                }
                this.generator.writeName(this.field);
                this.generator.copyCurrentEventExact(this.parser);
            }
        }
        return true;
    }

    private void captured() {
        this.capture.close();
        var value = JSON.readTree(this.captured.toByteArray());
        this.generator.writeName(this.field);
        if ("stats".equals(this.field)) {
            this.generator.writeRawValue(TrinoMessages.stats(value).toString());
        } else {
            this.errorName = value.path("errorName").asString("");
            this.refused = TrinoMessages.refused(value);
            this.generator.writeRawValue(TrinoMessages.error(value).toString());
        }
        this.captured = null;
        this.capture = null;
    }

    /** The path of an address the engine wrote; anything that is not a page is not passed on. */
    private static String pageOf(String address) {
        String path = java.net.URI.create(address).getRawPath();
        if (path == null || !PAGE.matcher(path).matches()) {
            throw new IllegalStateException("the engine named a page this endpoint does not serve");
        }
        return path;
    }
}
