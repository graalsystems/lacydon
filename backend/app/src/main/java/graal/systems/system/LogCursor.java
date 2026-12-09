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
 * Curseur du journal d'un run : où en est le lecteur, <strong>source par source</strong>.
 *
 * <p>L'ancien curseur était un seul horodatage commun à tous les pods, comparé en strict
 * {@code isAfter} : deux lignes de même horodatage, ou un pod qui écrivait plus tard qu'un autre,
 * étaient perdues. Ici, chaque source garde l'horodatage de sa dernière ligne livrée et le
 * <em>rang</em> à cet horodatage (combien de lignes de cette seconde exacte ont déjà été livrées) :
 * une ligne est nouvelle si elle est plus récente, ou de même horodatage et de rang supérieur.
 *
 * <p>Format opaque : {@code v2.} puis Base64url de lignes {@code source\tinstant\trang}. L'ancien
 * format (Base64 d'une date ISO) reste lu, avec son ancienne sémantique. Au-delà de
 * {@link #MAX_ENCODED} caractères, les positions se replient sur la plus ancienne (source
 * {@code *}, rang 0) : on peut alors relire des doublons, jamais perdre une ligne.
 */
public final class LogCursor {

    static final String V2 = "v2.";
    static final String ANY = "*";
    static final int MAX_ENCODED = 2048;

    /** Horodatage et rang de la prochaine ligne attendue à cet horodatage. */
    public record Position(Instant at, int rank) {
    }

    private final Map<String, Position> positions;
    /** Ancien curseur : un horodatage commun, strictement après. */
    private final Instant legacy;

    private LogCursor(Map<String, Position> positions, Instant legacy) {
        this.positions = positions;
        this.legacy = legacy;
    }

    public static LogCursor start() {
        return new LogCursor(Map.of(), null);
    }

    /** Un curseur illisible lève {@link IllegalArgumentException} : c'est une erreur de l'appelant. */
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
                throw new IllegalArgumentException("curseur de journal illisible");
            }
            positions.put(parts[0], new Position(Instant.parse(parts[1]), Integer.parseInt(parts[2])));
        }
        return new LogCursor(Collections.unmodifiableMap(positions), null);
    }

    /**
     * Depuis quand lire une source (le {@code sinceTime} de Kubernetes est à la seconde : on arrondit
     * en dessous et {@link #accepts} filtre le reste). {@code null} : depuis le début du run.
     */
    public Instant since(String source) {
        if (legacy != null) {
            return legacy.truncatedTo(ChronoUnit.SECONDS);
        }
        Position position = positions.getOrDefault(source, positions.get(ANY));
        return position == null ? null : position.at().truncatedTo(ChronoUnit.SECONDS);
    }

    /** {@code rank} : rang de la ligne parmi celles de la même source et du même horodatage exact. */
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

    /** Le curseur après livraison de {@code delivered} (triées par horodatage dans chaque source). */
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
            // Les sources muettes depuis l'ancien curseur repartent de lui, en inclusif : rien de perdu.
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
