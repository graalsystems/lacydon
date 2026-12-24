// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.util.List;
import java.util.Map;

/**
 * An event of a run's live log (SSE {@code GET /jobs/{id}/runs/{id}/logs/stream}).
 *
 * <ul>
 *   <li>{@code log}: a batch of {@link LogEntry}, {@code id} = the cursor after this batch (resume with
 *       {@code Last-Event-ID});</li>
 *   <li>{@code status}: {@code {status, terminal}}, at opening then on each change;</li>
 *   <li>{@code end}: the run is finished and its log read to the end; the server closes.</li>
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
