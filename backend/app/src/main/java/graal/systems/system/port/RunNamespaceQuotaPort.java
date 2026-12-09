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
 * Le ResourceQuota du namespace des runs de la plateforme ({@code graal.run.namespace}), en LECTURE SEULE (ADR 0089,
 * page « Abonnement »). Implémenté par {@code RunNamespaceQuotas} (ordonnanceur Kubernetes). Ne lève jamais pour un
 * refus ou une absence : la raison est dans {@link RunNamespaceQuota#status()}.
 */
public interface RunNamespaceQuotaPort {

    Mono<RunNamespaceQuota> read();
}
