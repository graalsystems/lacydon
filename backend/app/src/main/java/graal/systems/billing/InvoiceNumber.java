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
 * Le numéro d'une facture ou d'un avoir (décision D7, 2026-10-27, ADR 0098) : {@code GS-<année>-<rang>}, rang sur
 * quatre chiffres au moins ({@code GS-2026-0001}, puis {@code GS-2026-10000} au-delà de 9 999 : jamais tronqué).
 *
 * <ul>
 *   <li><strong>Une séquence par émetteur</strong>, pas par locataire : l'émetteur est l'exploitant de l'instance
 *       (l'éditeur en SaaS, l'opérateur chez un client) ; BOFiP BOI-TVA-DECLA-30-20-20-10 §110 : une série par client
 *       ne se justifie pas en principe.</li>
 *   <li><strong>Factures et avoirs dans la MÊME séquence</strong> : l'avoir est assimilé à une facture (CGI art. 289,
 *       I-5) et une série distincte doit être justifiée par les conditions d'exercice de l'activité (BOFiP §80) ; la
 *       nature du document est portée par le document (titre « Avoir », type 381 du XML Factur-X).</li>
 *   <li><strong>Rang remis à 1 chaque 1er janvier</strong> : l'année dans le numéro garantit que deux documents émis la
 *       même année ne portent jamais le même numéro (BOFiP §90). L'année est celle de la DATE D'ÉMISSION imprimée,
 *       en UTC comme toutes les dates de la facture ({@code InvoicePdfRenderer}, {@code FacturXWriter}).</li>
 * </ul>
 *
 * <p>Les documents émis avant D7 gardent leur numéro {@code GS<n>} (un numéro émis ne change pas).</p>
 *
 * @param value    le numéro, tel qu'imprimé et tel qu'identifiant ({@code invoice.id})
 * @param year     l'année civile de la séquence
 * @param rank     le rang dans l'année, à partir de 1
 * @param issuedAt l'instant d'émission, pris APRÈS le verrou de la séquence : l'ordre des numéros est celui des dates
 */
public record InvoiceNumber(String value, int year, long rank, Instant issuedAt) {

    public static final String PREFIX = "GS";

    /** Le format de D7 ; les numéros d'avant ({@code GS<n>}) ne le suivent pas. */
    public static final Pattern FORMAT = Pattern.compile("^GS-(\\d{4})-(\\d{4,})$");

    public static InvoiceNumber of(int year, long rank, Instant issuedAt) {
        if (rank < 1) {
            throw new IllegalArgumentException("invoice rank must be >= 1: " + rank);
        }
        return new InvoiceNumber(String.format("%s-%04d-%04d", PREFIX, year, rank), year, rank, issuedAt);
    }

    /** L'année civile (UTC) d'un instant d'émission. */
    public static int yearOf(Instant issuedAt) {
        return issuedAt.atOffset(ZoneOffset.UTC).getYear();
    }
}
