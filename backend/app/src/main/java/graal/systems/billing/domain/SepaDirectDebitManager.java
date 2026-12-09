package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.DueDirectDebit;
import graal.systems.billing.SepaDirectDebitBatch;
import graal.systems.billing.SepaMandate;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.LocalTransactionRepositoryAdapter;
import graal.systems.billing.adapter.SepaMandateRepositoryAdapter;
import graal.systems.billing.port.SepaDirectDebitManagerInputPort;
import graal.systems.billing.port.TenantManagerInputPort;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * Le fichier de prélèvement SEPA de l'opérateur (L01 vague 2, ADR 0038), {@code POST /sepa/direct-debits} :
 * les factures impayées dont le paiement attend un prélèvement sous un mandat déclaré au fournisseur
 * manuel, TOUS locataires, en un {@code pain.008.001.08} que l'opérateur dépose à sa banque.
 *
 * <ul>
 *   <li>Administrateur de la plateforme seul : le fichier porte les IBAN des débiteurs.</li>
 *   <li>Chaque transaction est d'abord marquée présentée ({@code pending} → {@code commited}, écriture
 *       conditionnelle) : deux fichiers générés en même temps ne portent jamais la même facture. Le
 *       règlement reste à la main ({@code PATCH /transactions/{id}}), une fois le relevé bancaire lu.</li>
 *   <li>Séquence FRST à la première présentation d'un mandat, RCUR ensuite.</li>
 *   <li>Un mandat révoqué ou introuvable : la transaction est laissée de côté, journalisée.</li>
 *   <li>Créancier non configuré (IBAN, ICS ou raison sociale) : 400 {@code SEPA_CREDITOR_NOT_CONFIGURED}.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SepaDirectDebitManager implements SepaDirectDebitManagerInputPort {

    private static final DateTimeFormatter BATCH = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final RbacService rbacService;
    private final LocalTransactionRepositoryAdapter transactions;
    private final SepaMandateRepositoryAdapter mandates;
    private final TenantManagerInputPort tenants;
    private final BillingProperties properties;
    private final InstantFactory instantFactory;

    private record Presented(DueDirectDebit due, SepaMandate mandate) {
    }

    @Override
    public Mono<SepaDirectDebitBatch> createBatch(Optional<LocalDate> collectionDate) {
        return this.rbacService.isPlatformAdministrator().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<SepaDirectDebitBatch>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            SepaPain008Writer.Creditor creditor = creditor();
            if (creditor == null) {
                return Mono.<SepaDirectDebitBatch>error(StandardErrorCodes.SEPA_CREDITOR_NOT_CONFIGURED.wrapAsException());
            }
            Instant now = this.instantFactory.now();
            LocalDate date = collectionDate.orElseGet(() -> LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(2));
            if (date.isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC))) {
                return Mono.<SepaDirectDebitBatch>error(StandardErrorCodes.SEPA_COLLECTION_DATE_INVALID.wrapAsException(date.toString()));
            }
            String messageId = "GRAAL-SDD-" + BATCH.format(now);
            return this.transactions.findDueDirectDebits()
                    .concatMap(due -> present(due, messageId, now))
                    .collectList()
                    .flatMap(presented -> {
                        if (presented.isEmpty()) {
                            return Mono.empty();
                        }
                        List<SepaPain008Writer.Debit> debits = presented.stream().map(SepaDirectDebitManager::debit).toList();
                        byte[] xml = SepaPain008Writer.write(messageId, now, date, creditor, debits);
                        BigDecimal total = debits.stream().map(SepaPain008Writer.Debit::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
                        log.info("SEPA file {} : {} direct debit(s), {} EUR, collection {}", messageId, debits.size(), total, date);
                        return Mono.just(new SepaDirectDebitBatch(messageId, debits.size(), total, xml));
                    });
        });
    }

    /** Marque d'abord la transaction présentée, puis le mandat ; rien si l'un manque. */
    private Flux<Presented> present(DueDirectDebit due, String messageId, Instant now) {
        String tenantId = due.transaction().getTenantId();
        return this.tenants.findTenantById(tenantId)
                .flatMap(tenant -> this.mandates.findActiveMandate(tenant, due.mandateReference())
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("SEPA: transaction {} of tenant {} skipped, mandate {} not active", due.transaction().getId(), tenantId, due.mandateReference());
                            return Mono.empty();
                        }))
                        .flatMap(mandate -> this.transactions.markPresented(tenant, due.transaction().getId(), messageId, now)
                                .flatMap(marked -> this.mandates.markCollected(tenant, mandate.reference(), now)
                                        .thenReturn(new Presented(due, mandate)))))
                .flux();
    }

    private static SepaPain008Writer.Debit debit(Presented p) {
        var tx = p.due().transaction();
        BigDecimal amount = tx.getTotal().getNumber().numberValueExact(BigDecimal.class);
        String invoice = StringUtils.defaultString(tx.getInvoiceId());
        return new SepaPain008Writer.Debit(
                invoice + "-" + StringUtils.left(tx.getId().replace("-", ""), 8),
                amount,
                tx.getTotal().getCurrency().getCurrencyCode(),
                p.mandate().reference(),
                p.mandate().signedAt() == null ? LocalDate.ofInstant(tx.getCreated(), ZoneOffset.UTC) : LocalDate.ofInstant(p.mandate().signedAt(), ZoneOffset.UTC),
                p.mandate().firstCollectionAt() == null,
                StringUtils.defaultIfBlank(p.mandate().holderName(), tx.getTenantId()),
                p.mandate().iban(),
                "Facture " + invoice);
    }

    private SepaPain008Writer.Creditor creditor() {
        String name = this.properties.creditorName();
        String iban = this.properties.getBank() == null ? null : StringUtils.trimToNull(this.properties.getBank().getIban());
        String ics = StringUtils.trimToNull(this.properties.getSepaCreditorIdentifier());
        if (name == null || iban == null || ics == null) {
            return null;
        }
        return new SepaPain008Writer.Creditor(name, iban, this.properties.getBank().getBic(), ics);
    }
}
