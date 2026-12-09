package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.Set;

/** La certification d'une table : {@code certified}, {@code deprecated} ou {@code none} ; l'auteur et la date viennent du serveur. */
public record TableCertification(String status, String note, String by, Instant at) {

    public static final String CERTIFIED = "certified";
    public static final String DEPRECATED = "deprecated";
    public static final String NONE = "none";
    public static final Set<String> STATUSES = Set.of(CERTIFIED, DEPRECATED, NONE);
}
