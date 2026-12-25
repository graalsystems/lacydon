package graal.systems.meta.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TablePreview;
import reactor.core.publisher.Mono;

/**
 * The preview of an engine table through the platform's Trino (2026-10-19), UNDER THE CALLER'S
 * IDENTITY: the {@code app} bridge goes through {@code system}'s {@code queryDataWarehouse}, hence through its
 * {@code /datawarehouse/read} permission, its "read-only" guard, the plan check and its caps.
 */
public interface TablePreviewAdapter {

    Mono<TablePreview> preview(Tenant tenant, TableEngine engine, int limit);

    /**
     * True if the CALLER has the permission that the preview requires ({@code /datawarehouse/read} on the platform's
     * trino warehouse for this tenant), without running a query (security review of 2026-10-20): the
     * min/max bounds of the statistics are values of the table, they follow this permission. False by default, and
     * false when there is no trino warehouse (no preview possible).
     */
    default Mono<Boolean> allowsPreview(Tenant tenant) {
        return Mono.just(false);
    }

    /**
     * The statistics of a table as the CALLER may see them (ADR 0136), for one who may preview: without the bounds of what
     * the access rules hide from them. Unchanged where no add-on module narrows the reads.
     */
    default Mono<TableStatistics> visibleTo(Tenant tenant, TableEngine engine, TableStatistics statistics) {
        return Mono.just(statistics);
    }
}
