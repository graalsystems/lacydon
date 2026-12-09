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

/** La page « Abonnement » d'une installation {@code self-hosted} (ADR 0089, chantier 5) : administrateur de la plateforme. */
public interface SubscriptionUsageManagerInputPort {

    Mono<SubscriptionUsage> getSubscriptionUsage(Tenant tenant, Instant from, Instant to);
}
