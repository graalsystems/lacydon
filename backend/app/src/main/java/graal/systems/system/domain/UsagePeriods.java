package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Endpoint;
import graal.systems.system.Stream;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.UsagePeriodRepositoryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PER-PERIOD billing of long-lived resources (2026-10-26, usage-based billing): serving
 * endpoint, running workspace, managed stream and warehouse. Before, an endpoint, a stream or a warehouse
 * was only billed on its DELETION, from its creation to now: an endpoint that ran all month
 * did not appear on the month's invoice, and everything fell in one block into the month of deletion.
 *
 * <p>A period closes on stop or deletion (the managers) and at each change of month
 * ({@code UsagePeriodCloser}, leader only). Closing = reserving the period ({@link
 * UsagePeriodRepositoryAdapter#claim}, one statement: never the same minute twice, even with two
 * replicas or when the month closing crosses a deletion), then writing the usage of
 * {@code max(start, end of the previous period) → until}, dated {@code until − 1 ms}: the last
 * instant of the period, the one the month's invoice includes (its upper bound is the 1st at 00:00 − 1 ms).</p>
 *
 * <p>The reservation comes BEFORE the usage write: a write that fails loses the period (ERROR
 * log), it never bills it twice. Without a period repository (tests that build the
 * managers by hand), the period starts at the start of the resource, as before.</p>
 */
@Slf4j
public final class UsagePeriods {

    public static final String ENDPOINT = "endpoint";
    public static final String WORKSPACE = "workspace";
    public static final String STREAM = "stream";
    public static final String DATAWAREHOUSE = "datawarehouse";

    private UsagePeriods() {
    }

    /** What a period bills: since when the resource has been running, its instances, its usage dimensions. */
    public record Resource(String kind, String id, Instant since, Map<String, Integer> instanceTypes, Map<String, String> dimensions) {
    }

    public static Resource endpoint(Endpoint endpoint, String projectId) {
        Map<String, String> dimensions = new HashMap<>();
        dimensions.put("endpoint_id", endpoint.getId());
        if (projectId != null) {
            dimensions.put("project_id", projectId);
        }
        return new Resource(ENDPOINT, endpoint.getId(), endpoint.getCreated(), one(endpoint.getInstanceType()), dimensions);
    }

    /** A workspace RUNNING since {@code since} (its last start, failing that its creation). */
    public static Resource workspace(Workspace workspace, Instant since) {
        Map<String, String> dimensions = new HashMap<>();
        dimensions.put("workspace_id", workspace.getId());
        if (workspace.getProjectId() != null && !workspace.getProjectId().isBlank()) {
            dimensions.put("project_id", workspace.getProjectId());
        }
        return new Resource(WORKSPACE, workspace.getId(), since, one(workspace.getInstanceType()), dimensions);
    }

    /** A stream: only a {@code managed} stream has instances to bill. */
    public static Resource stream(Stream stream) {
        Map<String, Integer> instanceTypes = StreamManager.MANAGED.equals(stream.getType())
                ? StreamManager.getInstanceTypesForManagedStream(stream) : Map.of();
        return new Resource(STREAM, stream.getId(), stream.getCreated(), instanceTypes, Map.of("stream_id", stream.getId()));
    }

    /**
     * A warehouse: only Starburst and the DEDICATED Trino (ADR 0100, lot 2) have dedicated instances; a schema of
     * the
     * platform's Trino, none.
     */
    public static Resource dataWarehouse(DataWarehouse dataWarehouse) {
        Map<String, Integer> instanceTypes = DataWarehouseManager.MANAGED.equals(dataWarehouse.getType())
                && (DataWarehouseManager.isStarburst(dataWarehouse) || DataWarehouseManager.isDedicatedSqlEngine(dataWarehouse))
                ? DataWarehouseManager.getInstanceTypesForManagedDataWarehouse(dataWarehouse) : Map.of();
        return new Resource(DATAWAREHOUSE, dataWarehouse.getId(), dataWarehouse.getCreated(), instanceTypes,
                Map.of("datawarehouse_id", dataWarehouse.getId()));
    }

    private static Map<String, Integer> one(String instanceType) {
        return instanceType == null ? Map.of() : Map.of(instanceType, 1);
    }

    /**
     * Closes the period of {@code resource} at {@code until}: reservation, then one usage line per instance
     * type. Never propagates an error (logged): the stop or deletion that triggers it takes place.
     */
    public static Mono<Void> close(UsagePeriodRepositoryAdapter periods, UsageRepositoryAdapter usages, Tenant tenant,
                                   Resource resource, Instant until) {
        Mono<Optional<Instant>> claim = periods == null ? Mono.just(Optional.empty())
                : periods.claim(tenant.getId(), resource.kind(), resource.id(), until);
        return claim
                .flatMap(previous -> {
                    Instant start = previous.filter(p -> resource.since() == null || p.isAfter(resource.since())).orElse(resource.since());
                    List<Usage> lines = lines(resource, start, until);
                    if (lines.isEmpty()) {
                        return Mono.<Void>empty();
                    }
                    log.debug("Period {} {}: {} → {}, {}", resource.kind(), resource.id(), start, until, lines);
                    // Line by line, as before this fix (createUsage): a failure does not prevent the following ones.
                    return reactor.core.publisher.Flux.fromIterable(lines)
                            .concatMap(line -> usages.createUsage(tenant, line)
                                    .onErrorResume(e -> {
                                        log.error("Period {} {} until {}: row {} not written", resource.kind(), resource.id(), until, line, e);
                                        return Mono.empty();
                                    }))
                            .then();
                })
                .onErrorResume(e -> {
                    log.error("Period {} {} until {}: usage not written", resource.kind(), resource.id(), until, e);
                    return Mono.empty();
                });
    }

    static List<Usage> lines(Resource resource, Instant start, Instant until) {
        long minutes = RunUsage.billedMinutes(start, until);
        if (minutes == 0L) {
            return List.of();
        }
        return resource.instanceTypes().entrySet().stream().map(e -> {
            Usage usage = new Usage();
            usage.setCreated(until.minusMillis(1));
            usage.setQuantity(minutes * e.getValue()); // usage in minutes
            usage.setProductType(ProductType.INSTANCE);
            usage.setProductReference(e.getKey());
            Map<String, String> dimensions = new HashMap<>(resource.dimensions());
            if (!ENDPOINT.equals(resource.kind()) && !WORKSPACE.equals(resource.kind())) {
                dimensions.put("instances", e.getValue().toString());
            }
            usage.setDimensions(Map.copyOf(dimensions));
            return usage;
        }).toList();
    }
}
