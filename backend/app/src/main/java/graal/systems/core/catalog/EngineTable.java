package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A table of the TECHNICAL catalog, as the synchronization carries it over into the governance
 * catalog: namespace, name, location, format, columns, last snapshot, metadata
 * file (a change = a commit) and table properties.
 */
public record EngineTable(String namespace, String name, String location, String format, List<EngineColumn> columns,
                          Long snapshotId, Instant snapshotAt, String metadataLocation, Map<String, String> properties) {
}
