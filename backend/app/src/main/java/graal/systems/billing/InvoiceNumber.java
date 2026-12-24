package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

/**
 * The number of an invoice or credit note (decision D7, 2026-10-27, ADR 0098): {@code GS-<year>-<rank>}, rank on
 * at least four digits ({@code GS-2026-0001}, then {@code GS-2026-10000} beyond 9,999: never truncated).
 *
 * <ul>
 *   <li><strong>One sequence per issuer</strong>, not per tenant: the issuer is the operator of the instance
 *       (the vendor in SaaS, the operator at a customer's site); BOFiP BOI-TVA-DECLA-30-20-20-10 §110: one
 *       series
 *       per customer is not justified in principle.</li>
 *   <li><strong>Invoices and credit notes in the SAME sequence</strong>: a credit note is treated as an invoice
 *   (CGI
 *       art. 289, I-5) and a distinct series must be justified by the way the business is run (BOFiP §80); the
 *       nature of the document is carried by the document (title "Credit", type 381 in the Factur-X XML).</li>
 *   <li><strong>Rank reset to 1 every January 1</strong>: the year in the number guarantees that two documents
 *   issued
 *       in the same year never carry the same number (BOFiP §90). The year is that of the printed ISSUE DATE,
 *       in UTC like all the invoice dates ({@code InvoicePdfRenderer}, {@code FacturXWriter}).</li>
 * </ul>
 *
 * <p>Documents issued before D7 keep their {@code GS<n>} number (an issued number does not change).</p>
 *
 * @param value    the number, as printed and as identifier ({@code invoice.id})
 * @param year     the calendar year of the sequence
 * @param rank     the rank within the year, starting at 1
 * @param issuedAt the issue instant, taken AFTER the sequence lock: the order of numbers is that of the dates
 */
public record InvoiceNumber(String value, int year, long rank, Instant issuedAt) {

    public static final String PREFIX = "GS";

    /** The D7 format; earlier numbers ({@code GS<n>}) do not follow it. */
    public static final Pattern FORMAT = Pattern.compile("^GS-(\\d{4})-(\\d{4,})$");

    public static InvoiceNumber of(int year, long rank, Instant issuedAt) {
        if (rank < 1) {
            throw new IllegalArgumentException("invoice rank must be >= 1: " + rank);
        }
        return new InvoiceNumber(String.format("%s-%04d-%04d", PREFIX, year, rank), year, rank, issuedAt);
    }

    /** The calendar year (UTC) of an issue instant. */
    public static int yearOf(Instant issuedAt) {
        return issuedAt.atOffset(ZoneOffset.UTC).getYear();
    }
}
