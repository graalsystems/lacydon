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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.InvoiceItem;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.core.Blob;
import graal.systems.core.*;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.*;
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
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcInvoiceRepositoryAdapterImpl implements InvoiceRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Invoice> invoiceMapper = (row, meta) -> {
        Invoice invoice = new Invoice();
        invoice.setId(row.get("id", String.class));

        MonetaryAmount total = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("total", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        invoice.setTotal(total);

        MonetaryAmount subTotal = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("sub_total", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        invoice.setSubTotal(subTotal);

        MonetaryAmount taxesTotal = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("taxes_total", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        invoice.setTaxesTotal(taxesTotal);

        invoice.setTenantId(row.get("tenant_id", String.class));
        invoice.setStatus(row.get("status", String.class));
        invoice.setStartPeriod(row.get("start_period", Instant.class));
        invoice.setEndPeriod(row.get("end_period", Instant.class));
        invoice.setCreated(row.get("created", Instant.class));
        invoice.setUpdated(row.get("updated", Instant.class));
        invoice.setDaysUntilDue(row.get("days_until_due", Instant.class));
        String kind = row.get("kind", String.class);
        invoice.setKind(kind == null ? Invoice.INVOICE : kind);
        invoice.setCreditedInvoiceId(row.get("credited_invoice_id", String.class));
        invoice.setCreditNoteId(row.get("credit_note_id", String.class));
        return invoice;
    };

    public final BiFunction<Row, RowMetadata, InvoiceItem> invoiceItemMapper = (row, meta) -> {
        InvoiceItem item = new InvoiceItem();
        item.setId(row.get("id", String.class));

        MonetaryAmount price = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(row.get("price", BigDecimal.class))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        item.setPrice(price);

        // `total` only exists since billing-updates-0.3: an earlier row is recomputed (price × quantity).
        BigDecimal lineTotal = row.get("total", BigDecimal.class);
        if (lineTotal == null) {
            BigDecimal quantity = row.get("quantity", BigDecimal.class);
            lineTotal = quantity == null ? BigDecimal.ZERO : row.get("price", BigDecimal.class).multiply(quantity);
        }
        MonetaryAmount total = Monetary.getDefaultAmountFactory()
                .setCurrency(Monetary.getCurrency(row.get("currency", String.class).toUpperCase(Locale.ROOT)))
                .setNumber(lineTotal)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
        item.setTotal(total);

        item.setProductType(ProductType.valueOf(row.get("product_type", String.class).toUpperCase()));
        item.setProductReference(row.get("product_reference", String.class));
        item.setQuantity(row.get("quantity", BigDecimal.class));
        return item;
    };
    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;
    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> {
        return row.get("total", Long.class);
    };

    @Override
    public Mono<Invoice> createInvoice(Tenant tenant, Invoice invoice) {
        log.debug("Storing invoice {} for tenant {}/{}", invoice, tenant.getName(), tenant.getId());
        return this.databaseClient
                .sql("""
                        insert into s_billing.invoice (
                            id, 
                            tenant_id,
                            total,
                            sub_total,
                            taxes_total,
                            currency,
                            status,
                            start_period,
                            end_period,
                            metadata,
                            days_until_due,
                            kind,
                            credited_invoice_id,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :total,
                            :sub_total,
                            :taxes_total,
                            :currency,
                            :status,
                            :start_period,
                            :end_period,
                            :metadata,
                            :days_until_due,
                            :kind,
                            :credited_invoice_id,
                            :created,
                            :updated
                        )
                        """)
                .bind("id", invoice.getId())
                .bind("tenant_id", tenant.getId())
                .bind("total", invoice.getTotal().getNumber().numberValueExact(BigDecimal.class))
                .bind("sub_total", invoice.getSubTotal().getNumber().numberValueExact(BigDecimal.class))
                .bind("taxes_total", invoice.getTaxesTotal().getNumber().numberValueExact(BigDecimal.class))
                .bind("currency", invoice.getTotal().getCurrency().getCurrencyCode())
                .bind("status", invoice.getStatus())
                .bind("start_period", invoice.getStartPeriod())
                .bind("end_period", invoice.getEndPeriod())
                .bind("days_until_due", invoice.getDaysUntilDue())
                .bind("kind", invoice.getKind() == null ? Invoice.INVOICE : invoice.getKind())
                .bind("credited_invoice_id", fromOrEmpty(invoice.getCreditedInvoiceId(), String.class))
                .bind("created", invoice.getCreated())
                .bind("updated", invoice.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, invoice.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(invoice)
                // ADR 0089: the unique index `invoice_tenant_period_unique` (billing-updates-0.5) refuses a second
                // non-canceled invoice for the same month, even when two concurrent writes have passed the check of
                // InvoiceManager (two leader replicas during the election window, automatic issuing and
                // POST /invoices at the same instant). The issuing transaction is rolled back, number included.
                .onErrorMap(e -> isPeriodConflict(e), e -> StandardErrorCodes.INVOICE_ALREADY_EXISTS.wrapAsException(
                        tenant.getId() + "/" + invoice.getStartPeriod()));
    }

    /** Index of the single invoice per tenant and per month (changelog billing-updates-0.5-facture-unique-par-mois). */
    static final String PERIOD_UNIQUE_INDEX = "invoice_tenant_period_unique";

    static boolean isPeriodConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if ((t instanceof org.springframework.dao.DataIntegrityViolationException
                    || t instanceof io.r2dbc.spi.R2dbcDataIntegrityViolationException)
                    && String.valueOf(t.getMessage()).contains(PERIOD_UNIQUE_INDEX)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    @Override
    public Mono<Void> deleteInvoice(Tenant tenant, Invoice invoice) {
        // A single (atomic) statement: the invoice lines and the invoice, in ITS
        // tenant, and never a PAID invoice — the manager's guard is replayed here, a
        // payment written in the meantime lets nothing go (2026-10-06).
        return this.databaseClient
                .sql("""
                        with target as (
                            select id from s_billing.invoice
                            where tenant_id = :tenant_id and id = :id and upper(coalesce(status, '')) <> 'PAID'
                        ), items as (
                            delete from s_billing.invoice_item
                            where tenant_id = :tenant_id and invoice_id in (select id from target)
                        )
                        delete from s_billing.invoice
                        where tenant_id = :tenant_id and id in (select id from target)
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("id", invoice.getId())
                .fetch().rowsUpdated()
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoice.getId())));
    }

    @Override
    public Mono<Invoice> updateInvoice(Tenant tenant, Invoice invoice) {
        return this.databaseClient
                .sql("""
                        update s_billing.invoice set 
                        metadata = :metadata,
                        status = :status,
                        credit_note_id = coalesce(:credit_note_id, credit_note_id),
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("credit_note_id", fromOrEmpty(invoice.getCreditNoteId(), String.class))
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, invoice.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("status", invoice.getStatus())
                .bind("updated", invoice.getUpdated())
                .bind("tenant_id", tenant.getId())
                .bind("id", invoice.getId())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(invoice, () -> StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoice.getId())))
                ;
    }

    /**
     * One statement per line, on the {@code DatabaseClient}: inside the issuing transaction
     * (L01, 2026-10-10). The old version bound an enum and a decimal quantity as an integer, and
     * named a column {@code total} that did not exist (added by {@code billing-updates-0.3}):
     * it had never run.
     */
    @Override
    public Mono<Void> createInvoiceItems(Tenant tenant, Invoice invoice, List<InvoiceItem> items) {
        return Flux.fromIterable(items)
                .concatMap(item -> this.databaseClient.sql("""
                                insert into s_billing.invoice_item (
                                    id, tenant_id, invoice_id, price, currency, product_type, product_reference, quantity, total
                                ) values (
                                    :id, :tenant_id, :invoice_id, :price, :currency, :product_type, :product_reference, :quantity, :total
                                )
                                """)
                        .bind("id", item.getId())
                        .bind("tenant_id", tenant.getId())
                        .bind("invoice_id", invoice.getId())
                        .bind("price", item.getPrice().getNumber().numberValueExact(BigDecimal.class))
                        .bind("currency", item.getPrice().getCurrency().getCurrencyCode())
                        .bind("product_type", item.getProductType().name())
                        .bind("product_reference", item.getProductReference())
                        .bind("quantity", item.getQuantity())
                        .bind("total", item.getTotal().getNumber().numberValueExact(BigDecimal.class)) // same currency as the price
                        .fetch().rowsUpdated())
                .then();
    }

    @Override
    public Mono<Invoice> findInvoiceForPeriod(Tenant tenant, Instant startPeriod) {
        return this.databaseClient
                .sql("select * from s_billing.invoice where tenant_id = :tenant_id and start_period = :start_period "
                        + "and kind = 'invoice' and upper(coalesce(status, '')) <> 'CANCELLED' order by created limit 1")
                .bind("tenant_id", tenant.getId())
                .bind("start_period", startPeriod)
                .map(this.invoiceMapper)
                .one();
    }

    @Override
    public Mono<Boolean> anyInvoiceForPeriod(Tenant tenant, Instant startPeriod) {
        return this.databaseClient
                .sql("select exists (select 1 from s_billing.invoice where tenant_id = :tenant_id and start_period = :start_period "
                        + "and kind = 'invoice') as found")
                .bind("tenant_id", tenant.getId())
                .bind("start_period", startPeriod)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("found", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Override
    public Flux<InvoiceItem> findInvoiceItems(Tenant tenant, Invoice invoice) {
        return this.databaseClient
                .sql("select * from s_billing.invoice_item where tenant_id = :tenant_id and invoice_id = :invoice_id order by product_type, product_reference")
                .bind("tenant_id", tenant.getId())
                .bind("invoice_id", invoice.getId())
                .map(this.invoiceItemMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Invoice>> findInvoices(Tenant tenant, Pageable pageable, Optional<String> status) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_billing.invoice where tenant_id = :tenant_id";
        String countSql = "select count(*) as total from s_billing.invoice where tenant_id = :tenant_id";
        if (status.isPresent()) {
            resultsSql += " and status = :f_status";
            filters.put("f_status", status.get());
            countSql += " and status = :f_status";
        }
        resultsSql += " order by created desc, id limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.invoiceMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .bind("tenant_id", tenant.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<Page<Invoice>> findAllInvoices(Pageable pageable, Optional<String> status) {
        // BOUND filters, never concatenated into the SQL (SQL injection found on 2026-10-06).
        java.util.Map<String, Object> filters = new java.util.HashMap<>();
        String resultsSql = "select * from s_billing.invoice where 1=1";
        String countSql = "select count(*) as total from s_billing.invoice where 1=1";
        if (status.isPresent()) {
            resultsSql += " and status = :f_status";
            filters.put("f_status", status.get());
            countSql += " and status = :f_status";
        }
        resultsSql += " order by created desc, id limit :limit offset :offset";

        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bindValues(filters)
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.invoiceMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bindValues(filters)
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2()));
    }

    @Override
    public Mono<Blob> downloadInvoiceById(Tenant tenant, String invoiceId) {
        return this.databaseClient
                .sql("select blob, blobmetadata from s_billing.invoice where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", invoiceId)
                .map((row, meta) -> {
                    byte[] bytes = row.get("blob", byte[].class);
                    BlobMetadata blobMetadata = JsonUtils.parseJson(getObjectMapper(), row.get("blobmetadata", String.class), new TypeReference<>() {
                    });

                    Blob blob = new BytesBlob(blobMetadata, bytes);
                    return blob;
                })
                .one();
    }

    @Override
    public Mono<Void> uploadInvoice(Tenant tenant, Invoice invoice, Blob blob) {
        Mono<byte[]> input = blob.toBytes();

        return input
                .flatMap(i ->
                        this.databaseClient
                                .sql("""
                                        update s_billing.invoice set 
                                        blob = :blob,
                                        blobmetadata = :blobmetadata
                                        where tenant_id = :tenant_id and id = :id
                                        """)
                                .bind("blob", i)
                                .bind("blobmetadata", JsonUtils.toJson(this.objectMapper, blob.getMetadata(), new TypeReference<>() {
                                }))
                                .bind("tenant_id", tenant.getId())
                                .bind("id", invoice.getId())
                                .then()
                );
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Invoice> findInvoiceById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_billing.invoice where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.invoiceMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Invoice> findUnpaidInvoices(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_billing.invoice where tenant_id = :tenant_id and status = 'UNPAID'")
                .bind("tenant_id", tenant.getId())
                .map(this.invoiceMapper)
                .all();
    }
}
