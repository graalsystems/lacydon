package graal.systems.billing.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.InvoiceNumber;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La numérotation des factures et avoirs sur un VRAI PostgreSQL (décision D7, ADR 0098) : {@code GS-<année>-<rang>},
 * une séquence par émetteur et par année civile, tirée dans la transaction qui écrit le document.
 *
 * <ul>
 *   <li>N émissions simultanées → les rangs 1..N, sans doublon ni trou, dans l'ordre de leurs dates d'émission ;</li>
 *   <li>une émission qui échoue après avoir tiré son numéro le REND (rollback) : la suivante le reçoit ;</li>
 *   <li>le 1er janvier, la séquence repart à 0001 ;</li>
 *   <li>la migration {@code billing-updates-0.6} reprend le compteur d'avant D7 quand des documents {@code GS<n>} ont été
 *       émis dans l'année (cas de dev : GS1…GS10 → GS-2026-0011), et part de 0001 sinon (cas de prod).</li>
 * </ul>
 */
class InvoiceNumberSequenceOnPostgresTest {

    static final String CHANGESET = "billing-updates-0.6-numerotation-annuelle";

    static ReplicaTestDatabase db;
    static R2DbcIdentifierGeneratorRepositoryAdapterImpl numbers;
    static R2DbcInvoiceRepositoryAdapterImpl invoices;
    static TransactionalOperator transactional;

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("invoice_number_sequence");
        db.migrate("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml");
        // Un client et un gestionnaire de transactions sur la MÊME fabrique : c'est ainsi que l'application lie la
        // connexion de la transaction aux instructions du DatabaseClient.
        ConnectionFactory factory = db.newConnectionFactory();
        DatabaseClient client = DatabaseClient.create(factory);
        numbers = new R2DbcIdentifierGeneratorRepositoryAdapterImpl(client);
        invoices = new R2DbcInvoiceRepositoryAdapterImpl(client, JsonMapper.builder().build());
        transactional = TransactionalOperator.create(new R2dbcTransactionManager(factory));
    }

    @BeforeEach
    void empty() throws Exception {
        db.execute("delete from s_billing.invoice_item");
        db.execute("delete from s_billing.invoice");
        db.execute("delete from s_billing.identifier where identifier like 'invoice:%'");
    }

    static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    static MonetaryAmount eur(String amount) {
        return Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(new BigDecimal(amount))
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create();
    }

    static Invoice invoice(String id, Instant created) {
        Invoice invoice = new Invoice();
        invoice.setId(id);
        invoice.setKind(Invoice.INVOICE);
        invoice.setStatus("UNPAID");
        invoice.setTotal(eur("12.00"));
        invoice.setSubTotal(eur("10.00"));
        invoice.setTaxesTotal(eur("2.00"));
        invoice.setStartPeriod(Instant.parse("2026-09-01T00:00:00Z"));
        invoice.setEndPeriod(Instant.parse("2026-09-30T23:59:59.999Z"));
        invoice.setCreated(created);
        invoice.setUpdated(created);
        invoice.setDaysUntilDue(created.plus(30, ChronoUnit.DAYS));
        return invoice;
    }

    /** Une émission comme {@code InvoiceManager} : numéro daté sous le verrou, écriture, travail (PDF), commit. */
    static Mono<Invoice> issue(String tenant, Supplier<Instant> clock, Duration work, boolean fail) {
        return numbers.nextInvoiceNumber(clock)
                .flatMap(number -> invoices.createInvoice(tenant(tenant), invoice(number.value(), number.issuedAt())))
                .delayUntil(i -> Mono.delay(work))
                .flatMap(i -> fail ? Mono.<Invoice>error(new IllegalStateException("rendu du PDF en échec")) : Mono.just(i))
                .as(transactional::transactional);
    }

    /** Une horloge qui avance d'une milliseconde à chaque lecture. */
    static Supplier<Instant> ticking(Instant from) {
        AtomicLong ticks = new AtomicLong();
        return () -> from.plusMillis(ticks.getAndIncrement());
    }

    /** La première colonne de chaque ligne, en JDBC (hors des transactions sous test). */
    static List<String> query(String sql) throws Exception {
        List<String> rows = new java.util.ArrayList<>();
        try (java.sql.Connection connection = db.connections().open();
             java.sql.Statement statement = connection.createStatement();
             java.sql.ResultSet result = statement.executeQuery(sql)) {
            while (result.next()) {
                rows.add(result.getString(1));
            }
        }
        return rows;
    }

    static List<String> issuedIds() throws Exception {
        return query("select id from s_billing.invoice order by created, id");
    }

    @Test
    @DisplayName("24 émissions simultanées : GS-2026-0001 à 0024, aucun doublon, aucun trou, numéros dans l'ordre des dates")
    void concurrentIssuesGetConsecutiveDistinctNumbers() throws Exception {
        int n = 24;
        Supplier<Instant> clock = ticking(Instant.parse("2026-11-01T02:00:00Z"));
        List<Invoice> issued = Flux.range(0, n)
                .flatMap(i -> issue("seq-" + i, clock, Duration.ofMillis(ThreadLocalRandom.current().nextInt(5, 40)), false), n)
                .collectList()
                .block(Duration.ofSeconds(60));

        List<String> expected = IntStream.rangeClosed(1, n).mapToObj(r -> String.format("GS-2026-%04d", r)).toList();
        assertThat(issued).extracting(Invoice::getId).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(query("select id from s_billing.invoice")).as("en base").containsExactlyInAnyOrderElementsOf(expected);
        assertThat(issued.stream().sorted(Comparator.comparing(Invoice::getCreated)).map(Invoice::getId).toList())
                .as("chronologique : rang croissant avec la date d'émission").containsExactlyElementsOf(expected);
        assertThat(query("select value::text from s_billing.identifier where identifier = 'invoice:2026'")).containsExactly(String.valueOf(n));
    }

    @Test
    @DisplayName("une émission qui échoue APRÈS avoir tiré son numéro le rend : l'émission concurrente, qui attendait, le reçoit")
    void aRolledBackIssueLeavesNoGap() throws Exception {
        Supplier<Instant> clock = ticking(Instant.parse("2026-11-01T02:00:00Z"));
        // A tire GS-2026-0001, travaille 400 ms, puis échoue ; B part pendant ce temps et attend le verrou.
        Mono<Object> failing = issue("rollback-a", clock, Duration.ofMillis(400), true).<Object>map(i -> i).onErrorResume(e -> Mono.just(e));
        Mono<Object> waiting = Mono.delay(Duration.ofMillis(100)).then(issue("rollback-b", clock, Duration.ZERO, false)).map(i -> i);
        List<Object> outcomes = Flux.merge(failing, waiting).collectList().block(Duration.ofSeconds(30));

        assertThat(outcomes).filteredOn(o -> o instanceof IllegalStateException).hasSize(1);
        assertThat(outcomes).filteredOn(o -> o instanceof Invoice).extracting(o -> ((Invoice) o).getId()).containsExactly("GS-2026-0001");
        assertThat(issuedIds()).containsExactly("GS-2026-0001");
        assertThat(issue("rollback-c", clock, Duration.ZERO, false).block().getId()).isEqualTo("GS-2026-0002");
        // Et un échec seul, sans concurrent.
        assertThatThrownBy(() -> issue("rollback-d", clock, Duration.ZERO, true).block()).hasMessageContaining("PDF");
        assertThat(issue("rollback-e", clock, Duration.ZERO, false).block().getId()).isEqualTo("GS-2026-0003");
    }

    @Test
    @DisplayName("le 1er janvier (UTC, l'heure des dates imprimées), la séquence repart à 0001 ; l'année précédente n'est pas touchée")
    void theSequenceRestartsEachCalendarYear() throws Exception {
        assertThat(issue("annee-1", () -> Instant.parse("2026-12-31T23:59:59.998Z"), Duration.ZERO, false).block().getId()).isEqualTo("GS-2026-0001");
        assertThat(issue("annee-2", () -> Instant.parse("2026-12-31T23:59:59.999Z"), Duration.ZERO, false).block().getId()).isEqualTo("GS-2026-0002");
        assertThat(issue("annee-3", () -> Instant.parse("2027-01-01T00:00:00Z"), Duration.ZERO, false).block().getId()).isEqualTo("GS-2027-0001");
        assertThat(issue("annee-4", () -> Instant.parse("2027-01-01T00:00:00.001Z"), Duration.ZERO, false).block().getId()).isEqualTo("GS-2027-0002");
        assertThat(query("select identifier || '=' || value from s_billing.identifier where identifier like 'invoice:%' order by 1"))
                .containsExactly("invoice:2026=2", "invoice:2027=2");
        assertThat(InvoiceNumber.of(2027, 10_000, Instant.EPOCH).value()).as("jamais tronqué").isEqualTo("GS-2027-10000");
        assertThat(InvoiceNumber.FORMAT.matcher("GS-2027-10000").matches()).isTrue();
        assertThat(InvoiceNumber.FORMAT.matcher("GS42").matches()).as("format d'avant D7").isFalse();
    }

    @Test
    @DisplayName("migration : des GS<n> déjà émis dans l'année → la séquence de l'année reprend leur compteur (dev : GS1…GS10 → GS-2026-0011)")
    void theMigrationContinuesTheLegacyCounterOfTheYear() throws Exception {
        int year = Instant.now().atOffset(ZoneOffset.UTC).getYear();
        Instant thisYear = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        for (int i = 1; i <= 10; i++) {
            invoices.createInvoice(tenant("legacy-" + i), invoice("GS" + i, thisYear.minusSeconds(60L * (11 - i)))).block();
        }
        replayMigration(10);
        Invoice next = issue("apres-migration", () -> Instant.now().truncatedTo(ChronoUnit.MILLIS), Duration.ZERO, false).block();
        assertThat(next.getId()).isEqualTo(String.format("GS-%d-0011", year));
        assertThat(query("select id from s_billing.invoice where id like 'GS_' or id like 'GS__' order by created"))
                .as("les numéros émis ne changent pas").hasSize(10).startsWith("GS1").endsWith("GS10");
        assertThat(query("select value::text from s_billing.identifier where identifier = 'invoice'"))
                .as("l'ancien compteur est gelé (verrou seulement)").containsExactly("10");
    }

    @Test
    @DisplayName("migration : aucun document de l'année (prod : aucune facture) → la séquence de l'année part de 0001")
    void theMigrationStartsAtOneWithoutDocumentsOfTheYear() throws Exception {
        int year = Instant.now().atOffset(ZoneOffset.UTC).getYear();
        // Des GS<n> d'une année PASSÉE seulement.
        Instant lastYear = Instant.parse((year - 1) + "-06-15T10:00:00Z");
        invoices.createInvoice(tenant("legacy-old"), invoice("GS1", lastYear)).block();
        replayMigration(1);
        assertThat(issue("annee-neuve", () -> Instant.now().truncatedTo(ChronoUnit.MILLIS), Duration.ZERO, false).block().getId())
                .isEqualTo(String.format("GS-%d-0001", year));

        // Base neuve (prod au 2026-10-27 : compteur 0, aucune facture).
        db.execute("delete from s_billing.invoice");
        db.execute("delete from s_billing.identifier where identifier like 'invoice:%'");
        replayMigration(0);
        assertThat(issue("prod", () -> Instant.now().truncatedTo(ChronoUnit.MILLIS), Duration.ZERO, false).block().getId())
                .isEqualTo(String.format("GS-%d-0001", year));
    }

    /** Remet l'état d'avant D7 (compteur {@code invoice} = {@code legacy}, aucune séquence annuelle) et rejoue le changeset. */
    static void replayMigration(long legacy) throws Exception {
        db.execute("delete from s_billing.identifier where identifier like 'invoice:%'");
        db.execute("update s_billing.identifier set value = " + legacy + " where identifier = 'invoice'");
        db.execute("delete from s_billing.databasechangelog where id = '" + CHANGESET + "'");
        db.migrate("s_billing", "classpath:/db/changelog/db.changelog-billing-master.xml");
        assertThat(query("select count(*)::text from s_billing.databasechangelog where id = '" + CHANGESET + "'")).containsExactly("1");
    }
}
