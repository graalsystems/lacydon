package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.billing.UsageForTypeAndReference;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.postgresql.codec.Json;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuple4;
import reactor.util.function.Tuples;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcUsageRepositoryAdapterImpl implements UsageRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Usage> usageMapper = (row, meta) -> {
        Usage usage = new Usage();
        usage.setId(row.get("id", String.class));
        usage.setProductReference(row.get("product_reference", String.class));
        usage.setProductType(ProductType.valueOf(row.get("product_type", String.class)));
        usage.setQuantity(row.get("quantity", Long.class));
        usage.setCreated(row.get("created", Instant.class));
        usage.setDimensions(JsonUtils.parseJson(getObjectMapper(), row.get("dimensions", String.class), new TypeReference<>() {
        }));
        return usage;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    private BiFunction<Row, RowMetadata, Tuple4<ProductType, String, Instant, Long>> costMapper = (row, meta) ->
            Tuples.of(
                    ProductType.valueOf(row.get("product_type", String.class)),
                    row.get("product_reference", String.class),
                    Instant.parse(row.get("day", String.class)),
                    row.get("quantity", Long.class)
            );

    @Override
    public Mono<List<UsageForTypeAndReference>> getUsageFor(Tenant tenant, Map<String, String> dimensions, Instant from, Instant to) {
        String sql = "select sum(quantity) as quantity, to_char(created,'YYYY-MM-DD\"T\"HH24:MI:\"00Z\"') as day, product_type, product_reference from s_billing.usage where tenant_id = :tenant_id";
        if (from != null) {
            sql += " and created >= :from";
        }
        if (to != null) {
            sql += " and created <= :to";
        }

        // Les dimensions sont LIEES en JSON, jamais collees dans le SQL (2026-10-10) : la valeur vient de
        // la query de l'appelant (?project=, ?job=…) — `'}' or '1'='1` lisait l'usage de tout le monde.
        boolean byDimensions = dimensions != null && !dimensions.isEmpty();
        if (byDimensions) {
            sql += " and dimensions @> :dimensions";
        }

        sql += " group by product_type, product_reference, to_char(created,'YYYY-MM-DD\"T\"HH24:MI:\"00Z\"') order by to_char(created,'YYYY-MM-DD\"T\"HH24:MI:\"00Z\"') asc";

        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId());

        if (from != null) {
            spec = spec.bind("from", from);
        }
        if (to != null) {
            spec = spec.bind("to", to);
        }
        if (byDimensions) {
            spec = spec.bind("dimensions", dimensionsJson(dimensions));
        }

        return spec
                .map(this.costMapper)
                .all()
                .collectList()
                .map(r -> {
                    Map<Tuple2<ProductType, String>, List<Tuple4<ProductType, String, Instant, Long>>> collect = r.stream().collect(Collectors.groupingBy(e -> Tuples.of(e.getT1(), e.getT2()), Collectors.toList()));
                    return collect.entrySet().stream().map(entry -> {
                        UsageForTypeAndReference usage = new UsageForTypeAndReference();
                        usage.setProductType(entry.getKey().getT1());
                        usage.setProductReference(entry.getKey().getT2());
                        usage.setTotal(new BigDecimal(entry.getValue().stream().mapToLong(e -> e.getT4()).sum()));
                        usage.setUsage(entry.getValue().stream().map(e -> new BigDecimal(e.getT4())).collect(Collectors.toList()));
                        usage.setPeriod(entry.getValue().stream().map(e -> e.getT3()).collect(Collectors.toList()));
                        return usage;
                    }).toList();
                });
    }

    @Override
    public Mono<Usage> createUsage(Tenant tenant, Usage usage) {
        usage.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_billing.usage(
                            id, 
                            tenant_id, 
                            product_reference, 
                            product_type,
                            quantity,
                            created,
                            dimensions
                        ) values (
                            :id, 
                            :tenant_id, 
                            :product_reference,
                            :product_type,
                            :quantity,
                            :created,
                            :dimensions
                        )
                        """)
                .bind("id", usage.getId())
                .bind("tenant_id", tenant.getId())
                .bind("product_reference", usage.getProductReference())
                .bind("product_type", usage.getProductType().toString())
                .bind("quantity", usage.getQuantity())
                .bind("created", usage.getCreated())
                .bind("dimensions", Json.of(JsonUtils.toJson(this.objectMapper, usage.getDimensions(), new TypeReference<>() {
                })))
                .then()
                .thenReturn(usage);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to) {
        String sql = "select * from s_billing.usage where tenant_id = :tenant_id and created > :from and created < :to";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("from", from)
                .bind("to", to)
                .map(this.usageMapper)
                .all();
    }

    @Override
    public Flux<Usage> findUsages(Tenant tenant, Instant from, Instant to, Map<String, String> dimensions) {
        String sql = "select * from s_billing.usage where tenant_id = :tenant_id and created > :from and created < :to";

        // Les dimensions sont LIEES en JSON, jamais collees dans le SQL (2026-10-10) : la valeur vient de
        // la query de l'appelant (?project=, ?job=…) — `'}' or '1'='1` lisait l'usage de tout le monde.
        boolean byDimensions = dimensions != null && !dimensions.isEmpty();
        if (byDimensions) {
            sql += " and dimensions @> :dimensions";
        }

        DatabaseClient.GenericExecuteSpec spec = this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("from", from)
                .bind("to", to);
        if (byDimensions) {
            spec = spec.bind("dimensions", dimensionsJson(dimensions));
        }
        return spec
                .map(this.usageMapper)
                .all();
    }

    private Json dimensionsJson(Map<String, String> dimensions) {
        return Json.of(JsonUtils.toJson(this.objectMapper, new java.util.TreeMap<>(dimensions), new TypeReference<>() {
        }));
    }

    /**
     * F8.12 (2026-10-10) : l'usage du locataire PAR PROJET (dimension {@code project_id}), somme par
     * produit sur la fenetre. Une ligne sans projet (espace sans projet, entrepot, endpoint…) est
     * rangee sous la cle {@code null}.
     */
    @Override
    public Mono<Map<String, List<UsageForTypeAndReference>>> getUsageByProject(Tenant tenant, Instant from, Instant to) {
        String sql = "select dimensions->>'project_id' as project_id, product_type, product_reference, sum(quantity) as quantity"
                + " from s_billing.usage where tenant_id = :tenant_id and created >= :from and created <= :to"
                + " group by dimensions->>'project_id', product_type, product_reference";
        return this.databaseClient.sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("from", from)
                .bind("to", to)
                .map((row, meta) -> {
                    UsageForTypeAndReference usage = new UsageForTypeAndReference();
                    usage.setProductType(ProductType.valueOf(row.get("product_type", String.class)));
                    usage.setProductReference(row.get("product_reference", String.class));
                    Number quantity = row.get("quantity", Number.class);
                    BigDecimal total = quantity == null ? BigDecimal.ZERO : new BigDecimal(quantity.toString());
                    usage.setTotal(total);
                    usage.setUsage(List.of(total));
                    usage.setPeriod(List.of(to));
                    return java.util.Map.entry(java.util.Optional.ofNullable(row.get("project_id", String.class)), usage);
                })
                .all()
                .collectList()
                .map(rows -> {
                    Map<String, List<UsageForTypeAndReference>> byProject = new java.util.LinkedHashMap<>();
                    for (var row : rows) {
                        byProject.computeIfAbsent(row.getKey().orElse(null), k -> new java.util.ArrayList<>()).add(row.getValue());
                    }
                    return byProject;
                });
    }

    /**
     * ADR 0089 : les lignes {@code INSTANCE} une par une (taux d'utilisation par projet, pic de vCPU alloués). Les
     * dimensions sont lues en SQL ({@code ->>}) : ni le JSON entier ni l'identifiant de la ligne ne sortent. Une
     * dimension {@code instances} illisible vaut 1.
     */
    @Override
    public Flux<graal.systems.billing.InstanceUsageLine> findInstanceUsageLines(String tenantId, Instant from, Instant to) {
        String sql = "select tenant_id, dimensions->>'project_id' as project_id, dimensions->>'run_id' as run_id,"
                + " dimensions->>'workspace_id' as workspace_id, dimensions->>'endpoint_id' as endpoint_id,"
                + " dimensions->>'instances' as instances, product_reference, quantity, created"
                + " from s_billing.usage where product_type = 'INSTANCE' and created >= :from";
        if (tenantId != null) {
            sql += " and tenant_id = :tenant_id";
        }
        if (to != null) {
            sql += " and created <= :to";
        }
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql).bind("from", from);
        if (tenantId != null) {
            spec = spec.bind("tenant_id", tenantId);
        }
        if (to != null) {
            spec = spec.bind("to", to);
        }
        return spec.map((row, meta) -> {
                    Number quantity = row.get("quantity", Number.class);
                    return new graal.systems.billing.InstanceUsageLine(
                            row.get("tenant_id", String.class),
                            row.get("project_id", String.class),
                            row.get("run_id", String.class),
                            row.get("workspace_id", String.class),
                            row.get("endpoint_id", String.class),
                            row.get("product_reference", String.class),
                            quantity == null ? 0L : quantity.longValue(),
                            instances(row.get("instances", String.class)),
                            row.get("created", Instant.class));
                })
                .all();
    }

    static int instances(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
