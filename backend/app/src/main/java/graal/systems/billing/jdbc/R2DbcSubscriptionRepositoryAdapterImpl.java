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

import graal.systems.core.NothingWrittenException;
import graal.systems.billing.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.billing.Subscription;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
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

import java.time.Instant;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcSubscriptionRepositoryAdapterImpl implements SubscriptionRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;
    public final BiFunction<Row, RowMetadata, Subscription> subscriptionMapper = (row, meta) -> {
        Subscription subscription = new Subscription();
        subscription.setId(row.get("id", String.class));
        subscription.setStatus(row.get("status", String.class));
        subscription.setCreated(row.get("created", Instant.class));
        subscription.setUpdated(row.get("updated", Instant.class));
        subscription.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        subscription.setCompany(JsonUtils.parseJson(getObjectMapper(), row.get("company", String.class), new TypeReference<>() {
        }));
        subscription.setContact(JsonUtils.parseJson(getObjectMapper(), row.get("contact", String.class), new TypeReference<>() {
        }));
        return subscription;
    };

    @Override
    public Mono<Subscription> createSubscription(Tenant tenant, Subscription subscription) {
        return this.databaseClient
                .sql("""
                        insert into s_billing.subscription (
                            id, 
                            tenant_id,
                            company,
                            contact,
                            status,
                            metadata,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :company,
                            :contact,
                            :status,
                            :metadata,
                            :created,
                            :updated
                        )
                        """)
                // 2026-10-26 (test de bout en bout de la facturation SaaS sur dev) : le statut n'était pas écrit — le
                // 201 rendait celui du corps, la ligne restait à NULL, et l'émission mensuelle (ADR 0089), qui lit un
                // statut vide comme « active », aurait facturé une souscription créée résiliée ou suspendue.
                .bind("status", fromOrEmpty(subscription.getStatus(), String.class))
                .bind("id", subscription.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", subscription.getCreated())
                .bind("updated", subscription.getUpdated())
                .bind("company", fromOrEmpty(JsonUtils.toJson(this.objectMapper, subscription.getCompany(), new TypeReference<>() {
                }), String.class))
                .bind("contact", JsonUtils.toJson(this.objectMapper, subscription.getContact(), new TypeReference<>() {
                }))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, subscription.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(subscription);
    }

    @Override
    public Mono<Void> deleteSubscription(Tenant tenant, Subscription subscription) {
        return this.databaseClient
                .sql("delete from s_billing.subscription where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", subscription.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.SUBSCRIPTION_NOT_FOUND.getError(subscription.getId())));
    }

    @Override
    public Mono<Subscription> updateSubscription(Tenant tenant, Subscription subscription) {
        return this.databaseClient
                .sql("""
                        update s_billing.subscription set 
                        company = :company,
                        contact = :contact,
                        status = :status,
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, subscription.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", subscription.getUpdated())
                .bind("company", fromOrEmpty(JsonUtils.toJson(this.objectMapper, subscription.getCompany(), new TypeReference<>() {
                }), String.class))
                // Le JSON du contact, comme à la création. Avant le 2026-10-06 : l'objet `Contact` lui-même,
                // qu'aucun codec R2DBC ne sait écrire — toute mise à jour d'abonnement échouait.
                .bind("contact", fromOrEmpty(JsonUtils.toJson(this.objectMapper, subscription.getContact(), new TypeReference<>() {
                }), String.class))
                // le statut (actif / résilié) est ce que lit la garde « prix en usage » (PriceManager, dette 60)
                .bind("status", fromOrEmpty(subscription.getStatus(), String.class))
                .bind("tenant_id", tenant.getId())
                .bind("id", subscription.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(subscription, () -> StandardErrorCodes.SUBSCRIPTION_NOT_FOUND.getError(subscription.getId())))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Subscription> findSubscriptions(Tenant tenant) {
        String sql = "select * from s_billing.subscription where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.subscriptionMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Subscription> findSubscriptionById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_billing.subscription where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.subscriptionMapper)
                .one();
    }
}
