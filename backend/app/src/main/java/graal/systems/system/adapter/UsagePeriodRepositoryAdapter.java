package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Optional;

/**
 * Up to when a resource that LASTS (endpoint, running workspace, managed stream and warehouse) has been
 * billed ({@code s_system.usage_period}, 2026-10-26). Each period closes on stop, on deletion
 * and at each change of month; reserving a period is atomic.
 */
public interface UsagePeriodRepositoryAdapter {

    /**
     * Reserves the billing of the resource up to {@code until}, in ONE statement. Returns:
     * <ul>
     *   <li>empty: already billed up to {@code until} or beyond (someone else did it) — nothing to write;</li>
     *   <li>{@code Optional.empty()}: first reservation — the period starts at the beginning of the
     *   resource;</li>
     *   <li>{@code Optional.of(t)}: the period starts at {@code t} (end of the previous one), or at the start of
     *       running if that is later.</li>
     * </ul>
     */
    Mono<Optional<Instant>> claim(String tenantId, String kind, String resourceId, Instant until);

    /**
     * The resources of ALL tenants that were running before {@code boundary} and are not yet
     * billed up to it: endpoints, non-stopped workspaces, {@code managed} streams and warehouses.
     */
    Flux<OpenResource> findOpenResources(Instant boundary);

    /** A resource to close; {@code projectId} may be null. */
    record OpenResource(String kind, String tenantId, String resourceId, String projectId) {
    }
}
