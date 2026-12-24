package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.RunNamespaceQuota;
import reactor.core.publisher.Mono;

/**
 * The ResourceQuota of the platform runs namespace ({@code graal.run.namespace}), READ-ONLY (ADR 0089,
 * "Subscription" page). Implemented by {@code RunNamespaceQuotas} (Kubernetes scheduler). Never throws for a
 * refusal or an absence: the reason is in {@link RunNamespaceQuota#status()}.
 */
public interface RunNamespaceQuotaPort {

    Mono<RunNamespaceQuota> read();
}
