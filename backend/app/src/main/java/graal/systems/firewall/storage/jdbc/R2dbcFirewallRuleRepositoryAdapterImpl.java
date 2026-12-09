package graal.systems.firewall.storage.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.firewall.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.FirewallRule;
import graal.systems.firewall.adapter.FirewallRuleRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcFirewallRuleRepositoryAdapterImpl implements FirewallRuleRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, FirewallRule> ruleMapper = (row, meta) -> {
        FirewallRule rule = new FirewallRule();
        rule.setId(row.get("id", String.class));
        rule.setType(row.get("type", String.class));
        rule.setSource(row.get("source", String.class));
        rule.setTarget(row.get("target", String.class));
        rule.setPorts(row.get("ports", String.class));
        rule.setProtocol(row.get("protocol", String.class));
        rule.setUpdated(row.get("updated", Instant.class));
        rule.setCreated(row.get("created", Instant.class));
        rule.setDescription(row.get("description", String.class));
        rule.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return rule;
    };

    @Override
    public Mono<FirewallRule> createFirewallRule(Tenant tenant, FirewallRule rule) {
        rule.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_firewall.firewall_rule (
                            id, 
                            tenant_id, 
                            type,
                            source,
                            target,
                            ports,
                            protocol,
                            created, 
                            description, 
                            updated,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :type,
                            :source,
                            :target,
                            :ports,
                            :protocol,
                            :created, 
                            :description, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", rule.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", rule.getType())
                .bind("source", rule.getSource())
                .bind("target", rule.getTarget())
                .bind("ports", rule.getPorts())
                .bind("protocol", rule.getProtocol())
                .bind("created", rule.getCreated())
                .bind("description", fromOrEmpty(rule.getDescription(), String.class))
                .bind("updated", rule.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, rule.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(rule);
    }

    @Override
    public Mono<FirewallRule> updateFirewallRule(Tenant tenant, FirewallRule rule) {
        return this.databaseClient
                .sql("""
                        update s_firewall.firewall_rule set 
                        description = :description, 
                        metadata = :metadata,
                        updated = :updated,
                        target = :target,
                        source = :source,
                        type = :type,
                        ports = :ports
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("description", fromOrEmpty(rule.getDescription(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, rule.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", rule.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("target", rule.getTarget())
                .bind("source", rule.getSource())
                .bind("ports", rule.getPorts())
                .bind("type", rule.getType())
                .bind("id", rule.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(rule, () -> StandardErrorCodes.FIREWALL_RULE_NOT_FOUND.getError(rule.getId())))
                ;
    }

    @Override
    public Mono<Void> deleteFirewallRule(Tenant tenant, FirewallRule rule) {
        return this.databaseClient
                .sql("delete from s_firewall.firewall_rule where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", rule.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.FIREWALL_RULE_NOT_FOUND.getError(rule.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<FirewallRule> findFirewallRules(Tenant tenant) {
        String sql = "select * from s_firewall.firewall_rule where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.ruleMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<FirewallRule> findFirewallRuleById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_firewall.firewall_rule where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.ruleMapper)
                .one();
    }
}
