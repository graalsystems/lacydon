package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.xml.XMLConstants;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.SchemaFactory;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Le fichier {@code pain.008.001.08} (ADR 0038) se VALIDE contre le XSD officiel d'ISO 20022
 * ({@code src/test/resources/sepa/pain.008.001.08.xsd}, téléchargé le 2026-10-11 depuis
 * iso20022.org/…/pain.008.001.08.xsd, non modifié) : ce que la banque de l'opérateur acceptera.
 */
class SepaPain008WriterTest {

    static void validate(byte[] xml) throws Exception {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        var schema = factory.newSchema(new StreamSource(SepaPain008WriterTest.class.getResourceAsStream("/sepa/pain.008.001.08.xsd")));
        schema.newValidator().validate(new StreamSource(new ByteArrayInputStream(xml)));
    }

    private static final SepaPain008Writer.Creditor CREDITOR = new SepaPain008Writer.Creditor(
            "Opérateur graal SAS", "FR76 3000 6000 0112 3456 7890 189", "AGRIFRPP", "FR12ZZZ123456");

    @Test
    @DisplayName("deux prélèvements (FRST et RCUR) : XML valide contre le XSD ISO 20022, totaux et séquences")
    void aFileWithFirstAndRecurringDebitsIsValid() throws Exception {
        byte[] xml = SepaPain008Writer.write("GRAAL-SDD-20261011093000", Instant.parse("2026-10-11T09:30:00Z"), LocalDate.of(2026, 10, 14), CREDITOR, List.of(
                new SepaPain008Writer.Debit("GS42-1a2b3c4d", new BigDecimal("145.44"), "EUR", "GRAAL-K7MW3QX9PZ4TB2HD", LocalDate.of(2026, 10, 1),
                        true, "Énergie Démo SA <test & co>", "DE89 3704 0044 0532 0130 00", "Facture GS42"),
                new SepaPain008Writer.Debit("GS43-9f8e7d6c", new BigDecimal("12"), "EUR", "GRAAL-K7MW3QX9PZ4TB2HE", LocalDate.of(2026, 9, 1),
                        false, "Alice Martin", "FR7630006000011234567890189", "Facture GS43")));

        validate(xml);
        String text = new String(xml, StandardCharsets.UTF_8);
        assertThat(text).contains("<NbOfTxs>2</NbOfTxs>").contains("<CtrlSum>157.44</CtrlSum>")
                .contains("<SeqTp>FRST</SeqTp>").contains("<SeqTp>RCUR</SeqTp>")
                .contains("<ReqdColltnDt>2026-10-14</ReqdColltnDt>")
                .contains("<IBAN>FR7630006000011234567890189</IBAN>")
                .contains("<BICFI>AGRIFRPP</BICFI>")
                .contains("<Id>FR12ZZZ123456</Id>")
                .contains("<MndtId>GRAAL-K7MW3QX9PZ4TB2HD</MndtId>")
                .contains("<InstdAmt Ccy=\"EUR\">145.44</InstdAmt>")
                .contains("<Nm>Energie Demo SA test co</Nm>")
                .contains("<Nm>Operateur graal SAS</Nm>")
                .doesNotContain("&");
    }

    @Test
    @DisplayName("créancier sans BIC : NOTPROVIDED, toujours valide ; aucun prélèvement : refus")
    void withoutBicAndWithoutDebits() throws Exception {
        byte[] xml = SepaPain008Writer.write("M1", Instant.parse("2026-10-11T09:30:00Z"), LocalDate.of(2026, 10, 14),
                new SepaPain008Writer.Creditor("Op", "FR7630006000011234567890189", null, "FR12ZZZ123456"),
                List.of(new SepaPain008Writer.Debit("E2E", new BigDecimal("1.5"), "EUR", "M", LocalDate.of(2026, 1, 1), false, "D",
                        "FR7630006000011234567890189", "R")));
        validate(xml);
        assertThat(new String(xml, StandardCharsets.UTF_8)).contains("<Id>NOTPROVIDED</Id>").contains("1.50");
        assertThrows(IllegalArgumentException.class, () -> SepaPain008Writer.write("M", Instant.now(), LocalDate.now(), CREDITOR, List.of()));
    }

    @Test
    @DisplayName("jeu de caractères SEPA et longueurs")
    void sepaCharset() {
        assertThat(SepaPain008Writer.text("Zoë & Ünal — ★ « test »", 70)).isEqualTo("Zoe Unal test");
        assertThat(SepaPain008Writer.text("x".repeat(80), 70)).hasSize(70);
        assertThat(SepaPain008Writer.id("a b".repeat(20))).hasSizeLessThanOrEqualTo(35).doesNotContain(" ");
    }
}
