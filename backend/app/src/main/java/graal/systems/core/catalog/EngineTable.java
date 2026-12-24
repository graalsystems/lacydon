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
 *
 * <p>{@code uuid} is the Iceberg table UUID, which a rename keeps; {@code null} where there is none (Hive
 * metastore, unreadable table).</p>
 */
public record EngineTable(String namespace, String name, String location, String format, List<EngineColumn> columns,
                          Long snapshotId, Instant snapshotAt, String metadataLocation, Map<String, String> properties,
                          String uuid) {

    /** A table with no identity of its own: it is matched by its name only. */
    public EngineTable(String namespace, String name, String location, String format, List<EngineColumn> columns,
                       Long snapshotId, Instant snapshotAt, String metadataLocation, Map<String, String> properties) {
        this(namespace, name, location, format, columns, snapshotId, snapshotAt, metadataLocation, properties, null);
    }
}
