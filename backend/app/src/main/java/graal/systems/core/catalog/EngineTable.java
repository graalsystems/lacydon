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
 * Une table du catalogue TECHNIQUE, telle que la synchronisation la reporte dans le catalogue de
 * gouvernance : namespace, nom, emplacement, format, colonnes, dernier instantané, fichier de
 * métadonnées (un changement = un commit) et propriétés de la table.
 */
public record EngineTable(String namespace, String name, String location, String format, List<EngineColumn> columns,
                          Long snapshotId, Instant snapshotAt, String metadataLocation, Map<String, String> properties) {
}
