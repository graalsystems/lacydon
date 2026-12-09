// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.util.List;
import java.util.Map;

/**
 * Un événement du journal en direct d'un run (SSE {@code GET /jobs/{id}/runs/{id}/logs/stream}).
 *
 * <ul>
 *   <li>{@code log} : un lot de {@link LogEntry}, {@code id} = le curseur après ce lot (reprise par
 *       {@code Last-Event-ID}) ;</li>
 *   <li>{@code status} : {@code {status, terminal}}, à l'ouverture puis à chaque changement ;</li>
 *   <li>{@code end} : le run est terminé et son journal lu jusqu'au bout ; le serveur ferme.</li>
 * </ul>
 */
public record LogStreamEvent(String type, String id, Object data) {

    public static final String LOG = "log";
    public static final String STATUS = "status";
    public static final String END = "end";

    public static LogStreamEvent log(String cursor, List<LogEntry> entries) {
        return new LogStreamEvent(LOG, cursor, entries);
    }

    public static LogStreamEvent status(String status, boolean terminal) {
        return new LogStreamEvent(STATUS, null, Map.of("status", status, "terminal", terminal));
    }

    public static LogStreamEvent end(String status) {
        return new LogStreamEvent(END, null, Map.of("status", status));
    }
}
