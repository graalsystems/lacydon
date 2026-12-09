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
 * La facturation PAR PÉRIODES des ressources qui durent (2026-10-26, facturation à l'usage) : endpoint de
 * serving, espace de travail en marche, flux et entrepôt gérés. Avant, un endpoint, un flux ou un entrepôt
 * n'était facturé qu'à sa SUPPRESSION, de sa création à maintenant : un endpoint qui tournait tout le mois
 * n'apparaissait pas dans la facture du mois, et tout tombait d'un bloc dans le mois de la suppression.
 *
 * <p>Une période se clôt à l'arrêt ou à la suppression (les gestionnaires) et à chaque changement de mois
 * ({@code UsagePeriodCloser}, leader seulement). Clore = réserver la période ({@link
 * UsagePeriodRepositoryAdapter#claim}, une instruction : jamais deux fois la même minute, même à deux
 * répliques ou quand la clôture du mois croise une suppression), puis écrire l'usage de
 * {@code max(début, fin de la période précédente) → until}, daté de {@code until − 1 ms} : le dernier
 * instant de la période, celui que la facture du mois inclut (sa borne haute est le 1er à 0 h − 1 ms).</p>
 *
 * <p>La réservation passe AVANT l'écriture de l'usage : une écriture qui échoue perd la période (journal
 * ERROR), elle ne la facture jamais deux fois. Sans dépôt des périodes (tests qui construisent les
 * gestionnaires à la main), la période part du début de la ressource, comme avant.</p>
 */
@Slf4j
public final class UsagePeriods {

    public static final String ENDPOINT = "endpoint";
    public static final String WORKSPACE = "workspace";
    public static final String STREAM = "stream";
    public static final String DATAWAREHOUSE = "datawarehouse";

    private UsagePeriods() {
    }

    /** Ce qu'une période facture : depuis quand la ressource tourne, ses instances, ses dimensions d'usage. */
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

    /** Un espace EN MARCHE depuis {@code since} (sa dernière mise en marche, à défaut sa création). */
    public static Resource workspace(Workspace workspace, Instant since) {
        Map<String, String> dimensions = new HashMap<>();
        dimensions.put("workspace_id", workspace.getId());
        if (workspace.getProjectId() != null && !workspace.getProjectId().isBlank()) {
            dimensions.put("project_id", workspace.getProjectId());
        }
        return new Resource(WORKSPACE, workspace.getId(), since, one(workspace.getInstanceType()), dimensions);
    }

    /** Un flux : seul un flux {@code managed} a des instances à facturer. */
    public static Resource stream(Stream stream) {
        Map<String, Integer> instanceTypes = StreamManager.MANAGED.equals(stream.getType())
                ? StreamManager.getInstanceTypesForManagedStream(stream) : Map.of();
        return new Resource(STREAM, stream.getId(), stream.getCreated(), instanceTypes, Map.of("stream_id", stream.getId()));
    }

    /**
     * Un entrepôt : seuls Starburst et le Trino DÉDIÉ (ADR 0100, lot 2) ont des instances dédiées ; un schéma du Trino
     * de la plateforme, aucune.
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
     * Clôt la période de {@code resource} à {@code until} : réservation, puis une ligne d'usage par type
     * d'instance. Ne propage jamais d'erreur (journalisée) : l'arrêt ou la suppression qui la déclenche a lieu.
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
                    log.debug("Période {} {} : {} → {}, {}", resource.kind(), resource.id(), start, until, lines);
                    // Ligne par ligne, comme avant ce correctif (createUsage) : un échec n'empêche pas les suivantes.
                    return reactor.core.publisher.Flux.fromIterable(lines)
                            .concatMap(line -> usages.createUsage(tenant, line)
                                    .onErrorResume(e -> {
                                        log.error("Période {} {} jusqu'à {} : ligne {} non écrite", resource.kind(), resource.id(), until, line, e);
                                        return Mono.empty();
                                    }))
                            .then();
                })
                .onErrorResume(e -> {
                    log.error("Période {} {} jusqu'à {} : usage non écrit", resource.kind(), resource.id(), until, e);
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
