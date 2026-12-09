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
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.core.PaymentMethod;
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
import java.util.Map;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcPaymentMethodRepositoryAdapterImpl implements LocalPaymentMethodRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, PaymentMethod> paymentMethodMapper = (row, meta) -> {
        PaymentMethod paymentMethod = new PaymentMethod();
        paymentMethod.setId(row.get("id", String.class));
        paymentMethod.setFavorite(row.get("favorite", Boolean.class));
        paymentMethod.setProvider(row.get("provider", String.class));
        paymentMethod.setStatus(row.get("status", String.class));
        paymentMethod.setRemotePaymentMethodId(row.get("remote_payment_method_id", String.class));
        paymentMethod.setDetails(JsonUtils.parseJson(getObjectMapper(), row.get("details", String.class), new TypeReference<>() {
        }));
        paymentMethod.setCreated(row.get("created", Instant.class));
        paymentMethod.setUpdated(row.get("updated", Instant.class));
        paymentMethod.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return paymentMethod;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.databaseClient
                .sql("""
                        insert into s_billing.payment_method (
                            id, 
                            tenant_id,
                            provider,
                            status,
                            remote_payment_method_id,
                            details,
                            favorite,
                            metadata,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :provider,
                            :status,
                            :remote_payment_method_id,
                            :details,
                            :favorite,
                            :metadata,
                            :created,
                            :updated
                        )
                        """)
                .bind("id", paymentMethod.getId())
                .bind("tenant_id", tenant.getId())
                .bind("provider", paymentMethod.getProvider())
                // L01 (2026-10-10) : le statut posé par le fournisseur (mandat signé, moyen Stripe vérifié)
                // n'était pas écrit — seul un webhook Stripe le posait, après coup.
                .bind("status", fromOrEmpty(paymentMethod.getStatus(), String.class))
                .bind("remote_payment_method_id", fromOrEmpty(paymentMethod.getRemotePaymentMethodId(), String.class))
                .bind("favorite", fromOrEmpty(paymentMethod.getFavorite(), Boolean.class))
                .bind("created", paymentMethod.getCreated())
                .bind("updated", paymentMethod.getUpdated())
                .bind("details", JsonUtils.toJson(this.objectMapper, paymentMethod.getDetails(), new TypeReference<>() {
                }))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, paymentMethod.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(paymentMethod);
    }

    @Override
    public Mono<Void> deletePaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.databaseClient
                .sql("delete from s_billing.payment_method where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", paymentMethod.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethod.getId())));
    }

    @Override
    public Mono<Void> updateFavoritePaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.databaseClient
                .sql("""
                        update s_billing.payment_method set 
                        favorite = (id = :id)
                        where tenant_id = :tenant_id
                        """)
                .bind("id", paymentMethod.getId())
                .bind("tenant_id", tenant.getId())
                .then()
                ;
    }

    @Override
    public Mono<PaymentMethod> updatePaymentMethodDetails(Tenant tenant, PaymentMethod paymentMethod) {
        return this.databaseClient
                .sql("""
                        update s_billing.payment_method set
                        details = :details,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("details", JsonUtils.toJson(this.objectMapper, paymentMethod.getDetails(), new TypeReference<>() {
                }))
                .bind("updated", paymentMethod.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", paymentMethod.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(paymentMethod, () -> StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethod.getId())));
    }

    @Override
    public Mono<Void> updatePaymentMethodStatusByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, String status, boolean favorite, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.payment_method set 
                        status = :status,
                        favorite = :favorite,
                        updated = :updated
                        where tenant_id = :tenant_id and remote_payment_method_id = :remote_payment_method_id
                        """)
                .bind("status", status)
                .bind("updated", now)
                .bind("favorite", favorite)
                .bind("remote_payment_method_id", remotePaymentMethodId)
                .bind("tenant_id", tenant.getId())
                .then()
                ;
    }

    @Override
    public Mono<Void> updatePaymentMethodMandateByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, Map<String, Object> mandate, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.payment_method set
                        metadata = jsonb_set(COALESCE(NULLIF(metadata, ''), '{}')::jsonb,'{mandate}', (:mandate)::jsonb)::text,
                        updated = :updated
                        where tenant_id = :tenant_id and remote_payment_method_id = :remote_payment_method_id
                        """)
                .bind("mandate", JsonUtils.toJson(this.objectMapper, mandate, new TypeReference<>() {
                }))
                .bind("updated", now)
                .bind("remote_payment_method_id", remotePaymentMethodId)
                .bind("tenant_id", tenant.getId())
                .then()
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<PaymentMethod> findPaymentMethodByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId) {
        return this.databaseClient
                .sql("select * from s_billing.payment_method where tenant_id = :tenant_id and remote_payment_method_id = :remote_payment_method_id")
                .bind("tenant_id", tenant.getId())
                .bind("remote_payment_method_id", remotePaymentMethodId)
                .map(this.paymentMethodMapper)
                .one();
    }

    @Override
    public Mono<PaymentMethod> updatePaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.databaseClient
                .sql("""
                        update s_billing.payment_method set 
                        metadata = :metadata,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, paymentMethod.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("updated", paymentMethod.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", paymentMethod.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(paymentMethod, () -> StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethod.getId())))
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<PaymentMethod> findPaymentMethods(Tenant tenant) {
        String sql = "select * from s_billing.payment_method where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.paymentMethodMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<PaymentMethod> findPaymentMethodById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_billing.payment_method where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.paymentMethodMapper)
                .one();
    }
}
