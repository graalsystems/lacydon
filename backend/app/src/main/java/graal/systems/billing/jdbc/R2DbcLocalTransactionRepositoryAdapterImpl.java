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
import graal.systems.billing.Constants;
import graal.systems.billing.DueDirectDebit;
import graal.systems.billing.Transaction;
import graal.systems.billing.adapter.LocalTransactionRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalTransactionRepositoryAdapterImpl implements LocalTransactionRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;
    public final BiFunction<Row, RowMetadata, Transaction> transactionMapper = (row, meta) -> {
        Transaction transaction = new Transaction();
        transaction.setId(row.get("id", String.class));

        MonetaryAmount total = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("amount", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        transaction.setTotal(total);

        transaction.setInvoiceId(row.get("invoice_id", String.class));

        transaction.setProvider(row.get("provider", String.class));
        transaction.setRemoteTransactionId(row.get("remote_transaction_id", String.class));
        transaction.setPaymentMethodId(row.get("payment_method_id", String.class));
        transaction.setStatus(row.get("status", String.class));
        transaction.setType(row.get("type", String.class));
        transaction.setInitiator(row.get("initiator", String.class));
        transaction.setInfos(row.get("infos", String.class));
        transaction.setPaymentReference(row.get("payment_reference", String.class));
        transaction.setTenantId(row.get("tenant_id", String.class));
        transaction.setCreated(row.get("created", Instant.class));
        transaction.setUpdated(row.get("updated", Instant.class));
        transaction.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return transaction;
    };
    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    @Override
    public Mono<Transaction> createTransaction(Tenant tenant, Transaction transaction) {
        return this.databaseClient
                .sql("""
                        insert into s_billing.transaction (
                            id, 
                            tenant_id,
                            invoice_id,
                            payment_method_id,
                            remote_transaction_id,
                            initiator,
                            provider,
                            type,
                            status,
                            amount,
                            currency,
                            infos,
                            payment_reference,
                            metadata,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :invoice_id,
                            :payment_method_id,
                            :remote_transaction_id,
                            :initiator,
                            :provider,
                            :type,
                            :status,
                            :amount,
                            :currency,
                            :infos,
                            :payment_reference,
                            :metadata,
                            :created,
                            :updated
                        )
                        """)
                .bind("id", transaction.getId())
                .bind("tenant_id", tenant.getId())
                .bind("invoice_id", transaction.getInvoiceId())
                // L01 (2026-10-10) : liait l'identifiant de la FACTURE (le chemin n'avait jamais tourné).
                .bind("payment_method_id", transaction.getPaymentMethodId())
                .bind("infos", fromOrEmpty(transaction.getInfos(), String.class))
                .bind("payment_reference", fromOrEmpty(transaction.getPaymentReference(), String.class))
                .bind("remote_transaction_id", fromOrEmpty(transaction.getRemoteTransactionId(), String.class))
                .bind("provider", fromOrEmpty(transaction.getProvider(), String.class))
                .bind("initiator", transaction.getInitiator())
                .bind("type", transaction.getType())
                .bind("status", transaction.getStatus())
                .bind("amount", transaction.getTotal().getNumber().numberValueExact(BigDecimal.class))
                .bind("currency", transaction.getTotal().getCurrency().getCurrencyCode())
                .bind("created", transaction.getCreated())
                .bind("updated", transaction.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, transaction.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(transaction);
    }

    @Override
    public Mono<Void> deleteTransaction(Tenant tenant, Transaction transaction) {
        return this.databaseClient
                .sql("delete from s_billing.transaction where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", transaction.getId())
                .then();
    }

    @Override
    public Mono<Transaction> updateTransaction(Tenant tenant, Transaction transaction) {
        return this.databaseClient
                .sql("""
                        update s_billing.transaction set
                        remote_transaction_id = :remote_transaction_id,
                        provider = :provider,
                        status = :status,
                        infos = :infos,
                        payment_reference = :payment_reference,
                        updated = :updated,
                        metadata = :metadata
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("infos", fromOrEmpty(transaction.getInfos(), String.class))
                .bind("payment_reference", fromOrEmpty(transaction.getPaymentReference(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, transaction.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("remote_transaction_id", fromOrEmpty(transaction.getRemoteTransactionId(), String.class))
                .bind("provider", fromOrEmpty(transaction.getProvider(), String.class))
                .bind("status", transaction.getStatus())
                .bind("updated", transaction.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", transaction.getId())
                .then()
                .thenReturn(transaction)
                ;
    }

    @Override
    public Mono<Transaction> updateTransactionStatusByRemoteTransactionId(Tenant tenant, String remoteTransactionId, String status, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.transaction set 
                        status = :status,
                        updated = :updated
                        where tenant_id = :tenant_id and remote_transaction_id = :remote_transaction_id
                        returning *
                        """)
                .bind("status", status)
                .bind("updated", now)
                .bind("remote_transaction_id", remoteTransactionId)
                .bind("tenant_id", tenant.getId())
                .map(this.transactionMapper)
                .one()
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Transaction>> findTransactions(Tenant tenant, Pageable pageable, Optional<String> status) {
        // Filtres LIÉS, jamais concaténés dans le SQL (injection SQL relevée le 2026-10-06).
        java.util.Map<String, Object> filtres = new java.util.HashMap<>();
        String resultsSql = "select * from s_billing.transaction where tenant_id = :tenant_id";
        String countSql = "select count(*) as total from s_billing.transaction where tenant_id = :tenant_id";
        if (status.isPresent()) {
            resultsSql += " and status = :f_status";
            filtres.put("f_status", status.get());
            countSql += " and status = :f_status";
        }
        resultsSql += " order by created desc, id limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filtres)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.transactionMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filtres)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<Page<Transaction>> findAllTransactions(Pageable pageable, Optional<String> status) {
        // Filtres LIÉS, jamais concaténés dans le SQL (injection SQL relevée le 2026-10-06).
        java.util.Map<String, Object> filtres = new java.util.HashMap<>();
        String resultsSql = "select * from s_billing.transaction where 1=1";
        String countSql = "select count(*) as total from s_billing.transaction where 1=1";
        if (status.isPresent()) {
            resultsSql += " and status = :f_status";
            filtres.put("f_status", status.get());
            countSql += " and status = :f_status";
        }
        resultsSql += " order by created desc, id limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filtres)
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.transactionMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filtres)
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<Transaction> settleTransaction(Tenant tenant, String id, String status, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.transaction set status = :status, updated = :updated
                        where tenant_id = :tenant_id and id = :id
                          and status in ('scheduled', 'pending', 'commited') and coalesce(provider, '') <> 'stripe'
                        returning *
                        """)
                .bind("status", status)
                .bind("updated", now)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.transactionMapper)
                .one();
    }

    @Override
    public Mono<Long> cancelOpenTransactions(Tenant tenant, String invoiceId, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.transaction set status = 'cancelled', updated = :updated
                        where tenant_id = :tenant_id and invoice_id = :invoice_id
                          and status in ('scheduled', 'pending', 'commited')
                        """)
                .bind("updated", now)
                .bind("tenant_id", tenant.getId())
                .bind("invoice_id", invoiceId)
                .fetch().rowsUpdated();
    }

    @Override
    public Flux<DueDirectDebit> findDueDirectDebits() {
        return this.databaseClient
                .sql("""
                        select t.*, pm.remote_payment_method_id as mandate_reference
                        from s_billing.transaction t
                        join s_billing.payment_method pm on pm.id = t.payment_method_id and pm.tenant_id = t.tenant_id
                        join s_billing.invoice i on i.id = t.invoice_id and i.tenant_id = t.tenant_id
                        where t.status = 'pending' and t.provider = 'manual'
                          and pm.details like '%"type":"sepa"%' and pm.remote_payment_method_id is not null
                          and upper(coalesce(i.status, '')) = 'UNPAID'
                        order by t.tenant_id, t.created, t.id
                        """)
                .map((row, meta) -> new DueDirectDebit(this.transactionMapper.apply(row, meta), row.get("mandate_reference", String.class)))
                .all();
    }

    @Override
    public Mono<Transaction> markPresented(Tenant tenant, String id, String batchId, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_billing.transaction set status = 'commited', updated = :updated,
                            infos = coalesce(infos, '') || ' — presented in SEPA file ' || :batch
                        where tenant_id = :tenant_id and id = :id and status = 'pending'
                        returning *
                        """)
                .bind("updated", now)
                .bind("batch", batchId)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.transactionMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Transaction> findTransactionById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_billing.transaction where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.transactionMapper)
                .one();
    }
}
