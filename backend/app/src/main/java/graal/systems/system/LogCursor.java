// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cursor of a run's log: where the reader is, <strong>source by source</strong>.
 *
 * <p>The old cursor was a single timestamp common to all pods, compared with a strict
 * {@code isAfter}: two lines with the same timestamp, or a pod writing later than another,
 * were lost. Here, each source keeps the timestamp of its last delivered line and the
 * <em>rank</em> at this timestamp (how many lines of that exact second have already been delivered):
 * a line is new if it is more recent, or has the same timestamp and a higher rank.
 *
 * <p>Opaque format: {@code v2.} then Base64url of {@code source\tinstant\trang} lines. The old
 * format (Base64 of an ISO date) is still read, with its old semantics. Beyond
 * {@link #MAX_ENCODED} characters, the positions fall back to the oldest one (source
 * {@code *}, rank 0): duplicates may then be re-read, never a line lost.
 */
public final class LogCursor {

    static final String V2 = "v2.";
    static final String ANY = "*";
    static final int MAX_ENCODED = 2048;

    /** Timestamp and rank of the next line expected at this timestamp. */
    public record Position(Instant at, int rank) {
    }

    private final Map<String, Position> positions;
    /** Old cursor: a common timestamp, strictly after. */
    private final Instant legacy;

    private LogCursor(Map<String, Position> positions, Instant legacy) {
        this.positions = positions;
        this.legacy = legacy;
    }

    public static LogCursor start() {
        return new LogCursor(Map.of(), null);
    }

    /** An unreadable cursor raises {@link IllegalArgumentException}: it is a caller error. */
    public static LogCursor parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return start();
        }
        if (!raw.startsWith(V2)) {
            String iso = new String(Base64.getDecoder().decode(raw.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
            return new LogCursor(Map.of(), DateTimeFormatter.ISO_DATE_TIME.parse(iso, Instant::from));
        }
        String body = new String(Base64.getUrlDecoder().decode(raw.substring(V2.length())), StandardCharsets.UTF_8);
        Map<String, Position> positions = new LinkedHashMap<>();
        for (String line : body.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\t");
            if (parts.length != 3) {
                throw new IllegalArgumentException("unreadable log cursor");
            }
            positions.put(parts[0], new Position(Instant.parse(parts[1]), Integer.parseInt(parts[2])));
        }
        return new LogCursor(Collections.unmodifiableMap(positions), null);
    }

    /**
     * Since when to read a source (Kubernetes' {@code sinceTime} is to the second: we round
     * down and {@link #accepts} filters the rest). {@code null}: since the start of the run.
     */
    public Instant since(String source) {
        if (legacy != null) {
            return legacy.truncatedTo(ChronoUnit.SECONDS);
        }
        Position position = positions.getOrDefault(source, positions.get(ANY));
        return position == null ? null : position.at().truncatedTo(ChronoUnit.SECONDS);
    }

    /** {@code rank}: rank of the line among those of the same source and exact same timestamp. */
    public boolean accepts(String source, Instant at, int rank) {
        if (legacy != null) {
            return at.isAfter(legacy);
        }
        Position position = positions.getOrDefault(source, positions.get(ANY));
        if (position == null) {
            return true;
        }
        int order = at.compareTo(position.at());
        return order > 0 || (order == 0 && rank >= position.rank());
    }

    /** The cursor after delivery of {@code delivered} (sorted by timestamp within each source). */
    public LogCursor advance(List<LogEntry> delivered) {
        if (delivered.isEmpty()) {
            return this;
        }
        Map<String, Position> next = new LinkedHashMap<>(legacy == null ? positions : Map.of());
        for (LogEntry entry : delivered) {
            Position previous = next.get(entry.getSource());
            int rank = previous != null && previous.at().equals(entry.getAt()) ? previous.rank() + 1 : 1;
            next.put(entry.getSource(), new Position(entry.getAt(), rank));
        }
        if (legacy != null) {
            // The sources silent since the old cursor restart from it, inclusively: nothing lost.
            next.putIfAbsent(ANY, new Position(legacy, 0));
        }
        return new LogCursor(Collections.unmodifiableMap(next), null);
    }

    public String encode() {
        if (legacy != null) {
            return Base64.getEncoder().encodeToString(DateTimeFormatter.ISO_INSTANT.format(legacy).getBytes(StandardCharsets.UTF_8));
        }
        String encoded = encode(positions);
        if (encoded.length() <= MAX_ENCODED) {
            return encoded;
        }
        Instant oldest = positions.values().stream().map(Position::at).min(Comparator.naturalOrder()).orElseThrow();
        return encode(Map.of(ANY, new Position(oldest, 0)));
    }

    private static String encode(Map<String, Position> positions) {
        StringBuilder body = new StringBuilder();
        positions.forEach((source, position) -> body.append(source).append('\t')
                .append(DateTimeFormatter.ISO_INSTANT.format(position.at())).append('\t').append(position.rank()).append('\n'));
        return V2 + Base64.getUrlEncoder().withoutPadding().encodeToString(body.toString().getBytes(StandardCharsets.UTF_8));
    }

    Map<String, Position> positions() {
        return positions;
    }
}
