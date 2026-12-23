package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.Set;

/** Table certification: {@code certified}, {@code deprecated} or {@code none}; author and date set by server. */
public record TableCertification(String status, String note, String by, Instant at) {

    public static final String CERTIFIED = "certified";
    public static final String DEPRECATED = "deprecated";
    public static final String NONE = "none";
    public static final Set<String> STATUSES = Set.of(CERTIFIED, DEPRECATED, NONE);
}
