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
 * What billing reads from the {@code system} context to set the ALLOCATED against the MEASURED (ADR 0089,
 * workstreams 4 and 5). Implemented by an in-memory bridge ({@code app/bridge/SystemBridges}).
 */
public interface ResourceMeasureAdapter {

    /** The catalog of instance types: id → size of one instance. */
    Mono<Map<String, InstanceSize>> instanceSizes(Tenant tenant);

    /** The measured consumption of each request, in order; {@link Measured#NONE} for what has no reading. */
    Mono<List<Measured>> measured(Tenant tenant, List<MeasureRequest> requests);

    /** The CPU ResourceQuota of the runs namespace; never an error on refusal or absence (see {@link RunQuota}). */
    Mono<RunQuota> runQuota();
}
