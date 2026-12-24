package graal.systems.billing.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.SubscriptionUsage;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** The "Subscription" page of a {@code self-hosted} install (ADR 0089, workstream 5): platform administrator. */
public interface SubscriptionUsageManagerInputPort {

    Mono<SubscriptionUsage> getSubscriptionUsage(Tenant tenant, Instant from, Instant to);
}
