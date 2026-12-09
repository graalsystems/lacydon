package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.MeasureRequest;
import graal.systems.billing.Measured;
import graal.systems.billing.RunQuota;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Ce que billing lit du contexte {@code system} pour mettre l'ALLOUÉ en regard du MESURÉ (ADR 0089, chantiers 4 et 5).
 * Implémenté par un pont en mémoire ({@code app/bridge/SystemBridges}).
 */
public interface ResourceMeasureAdapter {

    /** Le catalogue des types d'instance : identifiant → taille d'une instance. */
    Mono<Map<String, InstanceSize>> instanceSizes(Tenant tenant);

    /** La consommation mesurée de chaque demande, dans l'ordre ; {@link Measured#NONE} pour ce qui n'a aucun relevé. */
    Mono<List<Measured>> measured(Tenant tenant, List<MeasureRequest> requests);

    /** Le ResourceQuota CPU du namespace des runs ; jamais d'erreur pour un refus ou une absence (voir {@link RunQuota}). */
    Mono<RunQuota> runQuota();
}
