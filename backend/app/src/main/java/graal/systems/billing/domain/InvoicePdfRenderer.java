package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BankTransferCoordinates;
import graal.systems.billing.Constants;
import graal.systems.billing.Invoice;
import graal.systems.billing.InvoiceItem;
import graal.systems.billing.Subscription;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.InPersonDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.PaypalDetails;
import graal.systems.core.ProductType;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import org.apache.commons.lang3.StringUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

import javax.money.MonetaryAmount;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * La facture PDF (lot L01, 2026-10-10, ADR 0037), dessinée avec Apache PDFBox 3 (Apache-2.0) à la
 * place d'iText 8 (AGPLv3, retiré le 2026-09-30, R3.1). Pas de rendu HTML : une page A4 composée
 * à la main, police Metropolis embarquée (sous-ensemble, OFL), une page de plus quand les lignes
 * débordent.
 *
 * <p>Ce qu'elle porte : l'émetteur ({@code graal.billing.us}), le client (société de l'abonnement, à
 * défaut son contact), le numéro, les dates d'émission et d'échéance, la période, une ligne par produit
 * consommé, les totaux HT, TVA et TTC, le moyen de paiement, et — pour un virement ou un prélèvement —
 * la référence de paiement (le numéro de facture) avec les coordonnées bancaires de l'émetteur.
 * Ce qu'elle ne porte pas encore : la signature électronique et le XML Factur-X (ADR 0037, « reste »).</p>
 *
 * <p>Rendu en mémoire, sans réseau ni fichier : c'est du calcul, appelé hors de la boucle d'événements
 * par {@code InvoiceManager} ({@code Blocking.call}, la police se lit sur le classpath).</p>
 */
@Component
public class InvoicePdfRenderer {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.FRANCE).withZone(ZoneOffset.UTC);
    private static final float MARGIN = 50;
    private static final float WIDTH = PDRectangle.A4.getWidth();
    private static final float HEIGHT = PDRectangle.A4.getHeight();
    private static final float BOTTOM = 90;

    /** Tout ce qu'il faut pour rendre une facture. */
    public record Model(Tenant tenant, Invoice invoice, List<InvoiceItem> items, Subscription subscription,
                        PaymentMethod paymentMethod, Company issuer, BankTransferCoordinates bank,
                        String sepaCreditorIdentifier, String issuerSiren, String issuerEmail) {
    }

    /**
     * Les octets du PDF : un <b>PDF/A-3b</b> (profil de sortie sRGB, polices embarquées, métadonnées XMP)
     * qui embarque le XML Factur-X EN 16931 ({@link FacturXWriter}, ADR 0038) en fichier associé
     * {@code factur-x.xml} ({@code /AFRelationship /Alternative}). La signature vient ensuite
     * ({@code InvoiceSigner}, en mise à jour incrémentale : elle ne touche pas à ce contenu).
     */
    public byte[] render(Model model) {
        try (PDDocument document = new PDDocument()) {
            PDType0Font regular = load(document, "/fonts/Metropolis-Regular.ttf");
            PDType0Font bold = load(document, "/fonts/Metropolis-Bold.ttf");
            Writer writer = new Writer(document, regular, bold);
            draw(writer, model);
            writer.close();
            Calendar created = new GregorianCalendar(TimeZone.getTimeZone(ZoneOffset.UTC));
            Instant when = model.invoice().getCreated() == null ? Instant.EPOCH : model.invoice().getCreated().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            created.setTimeInMillis(when.toEpochMilli());
            String title = title(model.invoice()) + " " + model.invoice().getId();
            PDDocumentInformation info = document.getDocumentInformation();
            info.setTitle(title);
            info.setCreator(CREATOR);
            info.setProducer(PRODUCER);
            info.setCreationDate(created);
            info.setModificationDate(created);
            PdfA3.conform(document, title, when, created);
            PdfA3.attach(document, FacturXWriter.FILE_NAME, FacturXWriter.write(model), created,
                    "Factur-X " + FacturXWriter.CONFORMANCE_LEVEL + " — " + title);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Invoice " + model.invoice().getId() + " can not be rendered", e);
        }
    }

    static final String CREATOR = "graal";
    static final String PRODUCER = "graal (Apache PDFBox)";

    static String title(Invoice invoice) {
        return invoice.isCreditNote() ? "Avoir" : "Facture";
    }

    private static PDType0Font load(PDDocument document, String resource) throws IOException {
        try (InputStream in = InvoicePdfRenderer.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("font " + resource + " missing from the classpath");
            }
            return PDType0Font.load(document, in);
        }
    }

    private static void draw(Writer w, Model model) throws IOException {
        Invoice invoice = model.invoice();
        Company issuer = model.issuer() == null ? new Company() : model.issuer();

        // ── En-tête : émetteur à gauche, titre à droite ──
        w.text(MARGIN, w.y, 14, true, StringUtils.defaultIfBlank(issuer.getName(), "Émetteur non configuré"));
        w.right(WIDTH - MARGIN, w.y, 20, true, invoice.isCreditNote() ? "AVOIR" : "FACTURE");
        w.y -= 16;
        for (String line : address(issuer.getAddress(), issuer.getPostalCode(), issuer.getCity(), issuer.getCountry())) {
            w.text(MARGIN, w.y, 9, false, line);
            w.y -= 12;
        }
        if (StringUtils.isNotBlank(issuer.getVatId())) {
            w.text(MARGIN, w.y, 9, false, "TVA intracommunautaire : " + issuer.getVatId());
            w.y -= 12;
        }
        float top = HEIGHT - MARGIN - 34;
        w.right(WIDTH - MARGIN, top, 11, true, "N° " + invoice.getId());
        w.right(WIDTH - MARGIN, top - 14, 9, false, "Date d'émission : " + date(invoice.getCreated()));
        w.right(WIDTH - MARGIN, top - 26, 9, false, invoice.isCreditNote()
                ? "Annule la facture " + StringUtils.defaultString(invoice.getCreditedInvoiceId())
                : "Échéance : " + date(invoice.getDaysUntilDue()));
        w.right(WIDTH - MARGIN, top - 38, 9, false, "Période : du " + date(invoice.getStartPeriod()) + " au " + date(invoice.getEndPeriod()));
        w.y = Math.min(w.y, top - 52) - 18;

        // ── Client ──
        w.text(MARGIN, w.y, 10, true, "Facturé à");
        w.y -= 14;
        for (String line : customer(model)) {
            w.text(MARGIN, w.y, 9, false, line);
            w.y -= 12;
        }
        w.y -= 16;

        // ── Lignes ──
        float[] columns = {MARGIN, 300, 400, WIDTH - MARGIN};
        tableHeader(w, columns);
        if (model.items().isEmpty()) {
            w.text(MARGIN + 4, w.y, 9, false, "Aucune consommation facturable sur la période.");
            w.y -= 16;
        }
        for (InvoiceItem item : model.items()) {
            if (w.y < BOTTOM + 40) {
                w.newPage();
                tableHeader(w, columns);
            }
            w.text(columns[0] + 4, w.y, 9, false, StringUtils.abbreviate(product(item), 52));
            w.right(columns[2] - 8, w.y, 9, false, quantity(item));
            w.right(columns[3] - 4 - 90, w.y, 9, false, unitPrice(item));
            w.right(columns[3] - 4, w.y, 9, false, amount(item.getTotal()));
            w.y -= 14;
        }
        w.line(MARGIN, w.y + 6, WIDTH - MARGIN);
        w.y -= 12;

        // ── Totaux ──
        if (w.y < BOTTOM + 70) {
            w.newPage();
        }
        String vat = Constants.DEFAULT_VAT_PERCENTAGE.multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString();
        total(w, "Total HT", amount(invoice.getSubTotal()), false);
        total(w, "TVA " + vat + " %", amount(invoice.getTaxesTotal()), false);
        total(w, "Total TTC", amount(invoice.getTotal()), true);
        w.y -= 18;

        // ── Paiement ──
        if (w.y < BOTTOM + 90) {
            w.newPage();
        }
        w.text(MARGIN, w.y, 10, true, "Paiement");
        w.y -= 14;
        for (String line : payment(model)) {
            w.text(MARGIN, w.y, 9, false, line);
            w.y -= 12;
        }

        // ── Mentions (pied de la dernière page) ──
        w.y = BOTTOM - 20;
        for (String line : wrap(w, "En cas de retard de paiement, une pénalité égale à trois fois le taux d'intérêt légal est "
                + "exigible, ainsi qu'une indemnité forfaitaire de 40 euros pour frais de recouvrement (art. L441-10 du "
                + "Code de commerce). Pas d'escompte pour paiement anticipé.", 8, WIDTH - 2 * MARGIN)) {
            w.text(MARGIN, w.y, 8, false, line);
            w.y -= 10;
        }
    }

    private static void tableHeader(Writer w, float[] columns) throws IOException {
        w.fill(MARGIN, w.y - 5, WIDTH - 2 * MARGIN, 18);
        w.text(columns[0] + 4, w.y, 9, true, "Désignation");
        w.right(columns[2] - 8, w.y, 9, true, "Quantité");
        w.right(columns[3] - 4 - 90, w.y, 9, true, "Prix catalogue");
        w.right(columns[3] - 4, w.y, 9, true, "Montant HT");
        w.y -= 20;
    }

    private static void total(Writer w, String label, String value, boolean strong) throws IOException {
        w.right(WIDTH - MARGIN - 110, w.y, strong ? 11 : 9, strong, label);
        w.right(WIDTH - MARGIN - 4, w.y, strong ? 11 : 9, strong, value);
        w.y -= strong ? 16 : 13;
    }

    private static List<String> customer(Model model) {
        List<String> lines = new ArrayList<>();
        Subscription subscription = model.subscription();
        Company company = subscription == null ? null : subscription.getCompany();
        Contact contact = subscription == null ? null : subscription.getContact();
        if (company != null && StringUtils.isNotBlank(company.getName())) {
            lines.add(company.getName());
            lines.addAll(address(company.getAddress(), company.getPostalCode(), company.getCity(), company.getCountry()));
            if (StringUtils.isNotBlank(company.getVatId())) {
                lines.add("TVA intracommunautaire : " + company.getVatId());
            }
        }
        if (contact != null) {
            String name = StringUtils.trimToEmpty(StringUtils.trimToEmpty(contact.getFirstName()) + " " + StringUtils.trimToEmpty(contact.getLastName()));
            if (!name.isEmpty()) {
                lines.add(company != null && StringUtils.isNotBlank(company.getName()) ? "À l'attention de " + name : name);
            }
            if (StringUtils.isNotBlank(contact.getEmail())) {
                lines.add(contact.getEmail());
            }
        }
        lines.add("Compte graal : " + model.tenant().getId());
        return lines;
    }

    private static List<String> payment(Model model) {
        List<String> lines = new ArrayList<>();
        if (model.invoice().isCreditNote()) {
            lines.add("Avoir annulant la facture " + StringUtils.defaultString(model.invoice().getCreditedInvoiceId()) + ".");
            lines.add("REFUND_DUE".equalsIgnoreCase(model.invoice().getStatus())
                    ? "La facture était payée : le montant de l'avoir est remboursé par l'émetteur."
                    : "La facture n'est plus due : aucun paiement n'est attendu.");
            return lines;
        }
        PaymentMethod pm = model.paymentMethod();
        String reference = model.invoice().getId();
        BankTransferCoordinates bank = model.bank();
        boolean bankKnown = bank != null && !bank.isEmpty();
        if (pm != null && pm.getDetails() instanceof SepaDetails sepa) {
            lines.add("Prélèvement SEPA sur le compte " + StringUtils.defaultString(sepa.getIban()));
            if (StringUtils.isNotBlank(sepa.getMandateReference())) {
                lines.add("Mandat (RUM) : " + sepa.getMandateReference()
                        + (StringUtils.isNotBlank(model.sepaCreditorIdentifier()) ? " — ICS : " + model.sepaCreditorIdentifier() : ""));
            }
            lines.add("Référence du prélèvement : " + reference);
        } else if (pm != null && pm.getDetails() instanceof CreditCardDetails card) {
            lines.add("Carte " + StringUtils.defaultString(card.getNumber()) + ", débitée à l'échéance.");
        } else if (pm != null && pm.getDetails() instanceof PaypalDetails paypal) {
            lines.add("PayPal " + StringUtils.defaultString(paypal.getPayerEmail()));
        } else if (pm != null && pm.getDetails() instanceof TrialDetails) {
            lines.add("Couverte par le crédit d'essai.");
        } else {
            if (pm != null && pm.getDetails() instanceof InPersonDetails) {
                lines.add("Par virement bancaire.");
            } else {
                lines.add("Par virement bancaire (aucun moyen de paiement enregistré).");
            }
            lines.add("Référence de virement à indiquer : " + reference);
        }
        if (pm == null || pm.getDetails() instanceof InPersonDetails || pm.getDetails() == null) {
            if (bankKnown) {
                lines.add("Bénéficiaire : " + StringUtils.defaultString(bank.getBeneficiary()));
                lines.add("IBAN : " + group(StringUtils.defaultString(bank.getIban())) + "    BIC : " + StringUtils.defaultString(bank.getBic()));
            } else {
                lines.add("Coordonnées bancaires : à demander à l'émetteur.");
            }
        }
        return lines;
    }

    private static List<String> address(String street, String postalCode, String city, String country) {
        List<String> lines = new ArrayList<>();
        if (StringUtils.isNotBlank(street)) {
            lines.add(street.trim());
        }
        String town = StringUtils.trimToEmpty(StringUtils.trimToEmpty(postalCode) + " " + StringUtils.trimToEmpty(city));
        if (!town.isEmpty()) {
            lines.add(town);
        }
        if (StringUtils.isNotBlank(country)) {
            lines.add(country.trim());
        }
        return lines;
    }

    static String product(InvoiceItem item) {
        String type = item.getProductType() == null ? "" : switch (item.getProductType()) {
            case INSTANCE -> "Calcul";
            case EGRESS -> "Trafic sortant";
            case LOGS -> "Journaux";
            case SUPPORT -> "Support";
        };
        return (type + " " + StringUtils.defaultString(item.getProductReference())).trim();
    }

    static String quantity(InvoiceItem item) {
        BigDecimal quantity = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
        String unit = item.getProductType() == ProductType.INSTANCE ? " min" : item.getProductType() == ProductType.SUPPORT ? "" : " Go";
        return number(quantity, quantity.stripTrailingZeros().scale() > 0 ? 2 : 0) + unit;
    }

    static String unitPrice(InvoiceItem item) {
        String per = item.getProductType() == ProductType.INSTANCE ? " / mois" : item.getProductType() == ProductType.SUPPORT ? "" : " / Go";
        return amount(item.getPrice()) + per;
    }

    /** {@code 1 440,00 EUR} : espace ordinaire (la police n'a pas l'espace fine insécable), virgule décimale. */
    static String amount(MonetaryAmount amount) {
        if (amount == null) {
            return "—";
        }
        BigDecimal value = amount.getNumber().numberValueExact(BigDecimal.class).setScale(2, RoundingMode.HALF_UP);
        return number(value, 2) + " " + amount.getCurrency().getCurrencyCode();
    }

    static String number(BigDecimal value, int decimals) {
        DecimalFormatSymbols symbols = new DecimalFormatSymbols(Locale.FRANCE);
        symbols.setGroupingSeparator(' ');
        symbols.setDecimalSeparator(',');
        DecimalFormat format = new DecimalFormat(decimals == 0 ? "#,##0" : "#,##0." + "0".repeat(decimals), symbols);
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(value);
    }

    private static String group(String iban) {
        return iban.replaceAll("(.{4})(?!$)", "$1 ");
    }

    static String date(Instant instant) {
        return instant == null ? "—" : DATE.format(instant);
    }

    private static List<String> wrap(Writer w, String text, float size, float width) throws IOException {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (w.width(candidate, size, false) > width && !line.isEmpty()) {
                lines.add(line.toString());
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(candidate);
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        return lines;
    }

    /** Le flux de la page courante et la position verticale ; une page de plus au besoin. */
    private static final class Writer {
        private final PDDocument document;
        private final PDType0Font regular;
        private final PDType0Font bold;
        private PDPageContentStream stream;
        float y;

        Writer(PDDocument document, PDType0Font regular, PDType0Font bold) throws IOException {
            this.document = document;
            this.regular = regular;
            this.bold = bold;
            newPage();
        }

        void newPage() throws IOException {
            if (this.stream != null) {
                this.stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            this.document.addPage(page);
            this.stream = new PDPageContentStream(this.document, page);
            this.y = HEIGHT - MARGIN - 10;
        }

        void close() throws IOException {
            this.stream.close();
        }

        PDType0Font font(boolean strong) {
            return strong ? this.bold : this.regular;
        }

        /** Un caractère que la police n'a pas devient {@code ?} : un nom saisi ne casse pas la facture. */
        String safe(String text, boolean strong) {
            StringBuilder out = new StringBuilder();
            text.codePoints().forEach(cp -> {
                String c = new String(Character.toChars(cp));
                try {
                    font(strong).encode(c);
                    out.append(c);
                } catch (IOException | IllegalArgumentException e) {
                    out.append('?');
                }
            });
            return out.toString();
        }

        float width(String text, float size, boolean strong) throws IOException {
            return font(strong).getStringWidth(safe(text, strong)) / 1000 * size;
        }

        void text(float x, float y, float size, boolean strong, String text) throws IOException {
            if (text == null || text.isEmpty()) {
                return;
            }
            this.stream.beginText();
            this.stream.setFont(font(strong), size);
            this.stream.newLineAtOffset(x, y);
            this.stream.showText(safe(text, strong));
            this.stream.endText();
        }

        void right(float x, float y, float size, boolean strong, String text) throws IOException {
            text(x - width(text, size, strong), y, size, strong, text);
        }

        void line(float x1, float y, float x2) throws IOException {
            this.stream.setLineWidth(0.5f);
            this.stream.moveTo(x1, y);
            this.stream.lineTo(x2, y);
            this.stream.stroke();
        }

        void fill(float x, float y, float width, float height) throws IOException {
            this.stream.setNonStrokingColor(0.93f, 0.94f, 0.96f);
            this.stream.addRect(x, y, width, height);
            this.stream.fill();
            this.stream.setNonStrokingColor(0f, 0f, 0f);
        }
    }
}
