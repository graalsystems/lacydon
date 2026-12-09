package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Le fichier de prélèvement SEPA {@code pain.008.001.08} (ISO 20022, schéma « SEPA Core Direct Debit »),
 * écrit à la main (L01 vague 2, ADR 0038) : un {@code PmtInf} par séquence (FRST pour la première
 * présentation d'un mandat, RCUR ensuite), une {@code DrctDbtTxInf} par facture. Le XML se valide
 * contre le XSD officiel d'ISO 20022 (test {@code SepaPain008WriterTest}).
 *
 * <p>Jeu de caractères SEPA (EPC217-08) : lettres latines sans accent, chiffres et {@code / - ? : ( ) . , ' +}
 * et l'espace ; les accents sont retirés, tout autre caractère devient une espace. Longueurs bornées
 * (noms 70, libellé 140, identifiants 35).</p>
 */
public final class SepaPain008Writer {

    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /** Le créancier : l'opérateur de graal. */
    public record Creditor(String name, String iban, String bic, String creditorIdentifier) {
    }

    /** Un prélèvement : la facture, le mandat, le débiteur. */
    public record Debit(String endToEndId, BigDecimal amount, String currency, String mandateReference, LocalDate mandateSignedOn,
                        boolean first, String debtorName, String debtorIban, String remittance) {
    }

    private SepaPain008Writer() {
    }

    public static byte[] write(String messageId, Instant createdAt, LocalDate collectionDate, Creditor creditor, List<Debit> debits) {
        if (debits.isEmpty()) {
            throw new IllegalArgumentException("a pain.008 file carries at least one direct debit");
        }
        StringBuilder x = new StringBuilder(4096);
        x.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        x.append("<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pain.008.001.08\">\n");
        x.append("  <CstmrDrctDbtInitn>\n");
        x.append("    <GrpHdr>\n");
        el(x, 6, "MsgId", id(messageId));
        el(x, 6, "CreDtTm", DATE_TIME.format(createdAt.truncatedTo(ChronoUnit.SECONDS)));
        el(x, 6, "NbOfTxs", Integer.toString(debits.size()));
        el(x, 6, "CtrlSum", amount(sum(debits)));
        x.append("      <InitgPty>\n");
        el(x, 8, "Nm", text(creditor.name(), 70));
        x.append("      </InitgPty>\n");
        x.append("    </GrpHdr>\n");
        for (boolean first : new boolean[]{true, false}) {
            List<Debit> group = debits.stream().filter(d -> d.first() == first).toList();
            if (group.isEmpty()) {
                continue;
            }
            String sequence = first ? "FRST" : "RCUR";
            x.append("    <PmtInf>\n");
            el(x, 6, "PmtInfId", id(messageId + "-" + sequence));
            el(x, 6, "PmtMtd", "DD");
            el(x, 6, "NbOfTxs", Integer.toString(group.size()));
            el(x, 6, "CtrlSum", amount(sum(group)));
            x.append("      <PmtTpInf>\n");
            x.append("        <SvcLvl>\n");
            el(x, 10, "Cd", "SEPA");
            x.append("        </SvcLvl>\n");
            x.append("        <LclInstrm>\n");
            el(x, 10, "Cd", "CORE");
            x.append("        </LclInstrm>\n");
            el(x, 8, "SeqTp", sequence);
            x.append("      </PmtTpInf>\n");
            el(x, 6, "ReqdColltnDt", collectionDate.toString());
            x.append("      <Cdtr>\n");
            el(x, 8, "Nm", text(creditor.name(), 70));
            x.append("      </Cdtr>\n");
            account(x, 6, "CdtrAcct", creditor.iban());
            agent(x, 6, "CdtrAgt", creditor.bic());
            el(x, 6, "ChrgBr", "SLEV");
            schemeId(x, 6, creditor.creditorIdentifier());
            for (Debit debit : group) {
                x.append("      <DrctDbtTxInf>\n");
                x.append("        <PmtId>\n");
                el(x, 10, "EndToEndId", id(debit.endToEndId()));
                x.append("        </PmtId>\n");
                x.append("        <InstdAmt Ccy=\"").append(debit.currency()).append("\">").append(amount(debit.amount())).append("</InstdAmt>\n");
                x.append("        <DrctDbtTx>\n");
                x.append("          <MndtRltdInf>\n");
                el(x, 12, "MndtId", id(debit.mandateReference()));
                el(x, 12, "DtOfSgntr", debit.mandateSignedOn().toString());
                x.append("          </MndtRltdInf>\n");
                x.append("        </DrctDbtTx>\n");
                agent(x, 8, "DbtrAgt", null);
                x.append("        <Dbtr>\n");
                el(x, 10, "Nm", text(debit.debtorName(), 70));
                x.append("        </Dbtr>\n");
                account(x, 8, "DbtrAcct", debit.debtorIban());
                x.append("        <RmtInf>\n");
                el(x, 10, "Ustrd", text(debit.remittance(), 140));
                x.append("        </RmtInf>\n");
                x.append("      </DrctDbtTxInf>\n");
            }
            x.append("    </PmtInf>\n");
        }
        x.append("  </CstmrDrctDbtInitn>\n");
        x.append("</Document>\n");
        return x.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void account(StringBuilder x, int indent, String name, String iban) {
        String pad = " ".repeat(indent);
        x.append(pad).append('<').append(name).append(">\n");
        x.append(pad).append("  <Id>\n");
        el(x, indent + 4, "IBAN", iban.replaceAll("\\s", "").toUpperCase(java.util.Locale.ROOT));
        x.append(pad).append("  </Id>\n");
        x.append(pad).append("</").append(name).append(">\n");
    }

    /** BIC connu → {@code BICFI} ; sinon {@code Othr/Id NOTPROVIDED} (SEPA : l'IBAN suffit). */
    private static void agent(StringBuilder x, int indent, String name, String bic) {
        String pad = " ".repeat(indent);
        x.append(pad).append('<').append(name).append(">\n");
        x.append(pad).append("  <FinInstnId>\n");
        if (bic != null && !bic.isBlank()) {
            el(x, indent + 4, "BICFI", bic.trim().toUpperCase(java.util.Locale.ROOT));
        } else {
            x.append(pad).append("    <Othr>\n");
            el(x, indent + 6, "Id", "NOTPROVIDED");
            x.append(pad).append("    </Othr>\n");
        }
        x.append(pad).append("  </FinInstnId>\n");
        x.append(pad).append("</").append(name).append(">\n");
    }

    private static void schemeId(StringBuilder x, int indent, String ics) {
        String pad = " ".repeat(indent);
        x.append(pad).append("<CdtrSchmeId>\n");
        x.append(pad).append("  <Id>\n");
        x.append(pad).append("    <PrvtId>\n");
        x.append(pad).append("      <Othr>\n");
        el(x, indent + 8, "Id", id(ics));
        x.append(pad).append("        <SchmeNm>\n");
        el(x, indent + 10, "Prtry", "SEPA");
        x.append(pad).append("        </SchmeNm>\n");
        x.append(pad).append("      </Othr>\n");
        x.append(pad).append("    </PrvtId>\n");
        x.append(pad).append("  </Id>\n");
        x.append(pad).append("</CdtrSchmeId>\n");
    }

    private static void el(StringBuilder x, int indent, String name, String value) {
        x.append(" ".repeat(indent)).append('<').append(name).append('>').append(escape(value)).append("</").append(name).append(">\n");
    }

    private static BigDecimal sum(List<Debit> debits) {
        return debits.stream().map(Debit::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    static String amount(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** Un identifiant SEPA : 35 caractères au plus, du jeu restreint, sans espace. */
    static String id(String value) {
        String cleaned = text(value, 35).replace(' ', '-');
        return cleaned.isEmpty() ? "NOTPROVIDED" : cleaned;
    }

    /** Le jeu de caractères SEPA : accents retirés, le reste remplacé par une espace. */
    static String text(String value, int max) {
        if (value == null) {
            return "";
        }
        String ascii = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        StringBuilder out = new StringBuilder();
        for (char c : ascii.toCharArray()) {
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "/-?:().,'+ ".indexOf(c) >= 0;
            out.append(ok ? c : ' ');
        }
        String trimmed = out.toString().replaceAll("\\s+", " ").trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max).trim();
    }

    private static String escape(String value) {
        // Le jeu SEPA exclut déjà & < > " ; l'apostrophe reste et n'a pas à être échappée dans un texte.
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
