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
import graal.systems.core.PaymentMethod;
import graal.systems.core.ProductType;
import graal.systems.core.SepaDetails;
import org.apache.commons.lang3.StringUtils;

import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * The Factur-X XML (<b>EN 16931</b> profile, UN/CEFACT CII D16B syntax) embedded in the PDF/A-3 of each
 * invoice and each credit note (L01 wave 2, ADR 0038). Written by hand, without a library: a graal
 * invoice has a single VAT rate (category S, {@value #VAT_RATE} %), one line per product, one payment method.
 * Validated in the tests by the Mustang validator (XSD + EN 16931 Schematron + veraPDF).
 *
 * <ul>
 *   <li>Invoice: type 380; credit note: type 381, POSITIVE amounts (EN 16931) and original invoice in
 *       {@code InvoiceReferencedDocument} (BT-25).</li>
 *   <li>Monthly instance price, quantity in minutes: {@code BasisQuantity} 43,200 MIN (BT-149).</li>
 *   <li>Payment: 59 (SEPA direct debit, with RUM and ICS) if the method is a mandate and the ICS is
 *       configured; 48 (card); 58 (SEPA credit transfer, issuer's IBAN) if the IBAN is configured; otherwise
 *       1.</li>
 *   <li>An invoice without consumption carries a zero line (EN 16931 requires at least one line, BR-16).</li>
 * </ul>
 */
public final class FacturXWriter {

    public static final String FILE_NAME = "factur-x.xml";
    public static final String CONFORMANCE_LEVEL = "EN 16931";
    static final String VAT_RATE = "20";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private FacturXWriter() {
    }

    public static byte[] write(InvoicePdfRenderer.Model model) {
        Invoice invoice = model.invoice();
        boolean credit = invoice.isCreditNote();
        String currency = invoice.getTotal() == null ? Constants.DEFAULT_CURRENCY : invoice.getTotal().getCurrency().getCurrencyCode();
        Company issuer = model.issuer() == null ? new Company() : model.issuer();
        StringBuilder x = new StringBuilder(8192);
        x.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        x.append("<rsm:CrossIndustryInvoice xmlns:rsm=\"urn:un:unece:uncefact:data:standard:CrossIndustryInvoice:100\"")
                .append(" xmlns:ram=\"urn:un:unece:uncefact:data:standard:ReusableAggregateBusinessInformationEntity:100\"")
                .append(" xmlns:qdt=\"urn:un:unece:uncefact:data:standard:QualifiedDataType:100\"")
                .append(" xmlns:udt=\"urn:un:unece:uncefact:data:standard:UnqualifiedDataType:100\">\n");
        x.append("<rsm:ExchangedDocumentContext><ram:GuidelineSpecifiedDocumentContextParameter><ram:ID>urn:cen.eu:en16931:2017</ram:ID>")
                .append("</ram:GuidelineSpecifiedDocumentContextParameter></rsm:ExchangedDocumentContext>\n");
        x.append("<rsm:ExchangedDocument>");
        tag(x, "ram:ID", invoice.getId());
        tag(x, "ram:TypeCode", credit ? "381" : "380");
        x.append("<ram:IssueDateTime>").append(date(invoice.getCreated())).append("</ram:IssueDateTime>");
        if (credit && invoice.getCreditedInvoiceId() != null) {
            note(x, "Avoir annulant la facture " + invoice.getCreditedInvoiceId(), null);
        }
        // Mandatory statements (art. L441-9 and L441-10 of the French Commercial Code; BR-FR-05: codes PMT, PMD, AAB).
        note(x, "En cas de retard de paiement, indemnité forfaitaire pour frais de recouvrement de 40 euros.", "PMT");
        note(x, "En cas de retard de paiement, pénalité égale à trois fois le taux d'intérêt légal.", "PMD");
        note(x, "Pas d'escompte pour paiement anticipé.", "AAB");
        x.append("</rsm:ExchangedDocument>\n");
        x.append("<rsm:SupplyChainTradeTransaction>\n");

        List<InvoiceItem> items = model.items();
        int line = 0;
        if (items.isEmpty()) {
            line(x, ++line, "Aucune consommation facturable", BigDecimal.ZERO, "C62", BigDecimal.ZERO, null, BigDecimal.ZERO);
        }
        for (InvoiceItem item : items) {
            BigDecimal quantity = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity().abs();
            BigDecimal price = amount(item.getPrice()).abs();
            BigDecimal basis = item.getProductType() == ProductType.INSTANCE ? BigDecimal.valueOf(Constants.MINUTES_IN_MONTH) : null;
            line(x, ++line, InvoicePdfRenderer.product(item), quantity, unit(item.getProductType()), price, basis, amount(item.getTotal()).abs());
        }

        x.append("<ram:ApplicableHeaderTradeAgreement>");
        x.append("<ram:SellerTradeParty>");
        tag(x, "ram:Name", StringUtils.defaultIfBlank(issuer.getName(), "Émetteur non configuré"));
        if (StringUtils.isNotBlank(model.issuerSiren())) {
            x.append("<ram:SpecifiedLegalOrganization><ram:ID schemeID=\"0002\">").append(esc(model.issuerSiren().replaceAll("\\s", "")))
                    .append("</ram:ID></ram:SpecifiedLegalOrganization>");
        }
        address(x, issuer.getPostalCode(), issuer.getAddress(), issuer.getCity(), country(issuer));
        email(x, model.issuerEmail());
        if (StringUtils.isNotBlank(issuer.getVatId())) {
            x.append("<ram:SpecifiedTaxRegistration><ram:ID schemeID=\"VA\">").append(esc(issuer.getVatId().trim())).append("</ram:ID></ram:SpecifiedTaxRegistration>");
        }
        x.append("</ram:SellerTradeParty>");
        Subscription subscription = model.subscription();
        Company buyer = subscription == null ? null : subscription.getCompany();
        Contact contact = subscription == null ? null : subscription.getContact();
        x.append("<ram:BuyerTradeParty>");
        tag(x, "ram:Name", buyerName(model, buyer, contact));
        address(x, buyer == null ? null : buyer.getPostalCode(), buyer == null ? null : buyer.getAddress(),
                buyer == null ? null : buyer.getCity(), buyer == null ? "FR" : country(buyer));
        email(x, contact == null ? null : contact.getEmail());
        if (buyer != null && StringUtils.isNotBlank(buyer.getVatId())) {
            x.append("<ram:SpecifiedTaxRegistration><ram:ID schemeID=\"VA\">").append(esc(buyer.getVatId().trim())).append("</ram:ID></ram:SpecifiedTaxRegistration>");
        }
        x.append("</ram:BuyerTradeParty>");
        x.append("</ram:ApplicableHeaderTradeAgreement>\n");
        // The delivery of the service: the end of the billed period (never an empty element, PEPPOL-EN16931-R008).
        x.append("<ram:ApplicableHeaderTradeDelivery><ram:ActualDeliverySupplyChainEvent><ram:OccurrenceDateTime>")
                .append(date(invoice.getEndPeriod() == null ? invoice.getCreated() : invoice.getEndPeriod()))
                .append("</ram:OccurrenceDateTime></ram:ActualDeliverySupplyChainEvent></ram:ApplicableHeaderTradeDelivery>\n");

        x.append("<ram:ApplicableHeaderTradeSettlement>");
        PaymentMethod pm = model.paymentMethod();
        BankTransferCoordinates bank = model.bank();
        String ics = StringUtils.trimToNull(model.sepaCreditorIdentifier());
        boolean directDebit = !credit && pm != null && pm.getDetails() instanceof SepaDetails sepa
                && StringUtils.isNotBlank(sepa.getMandateReference()) && ics != null;
        if (directDebit) {
            tag(x, "ram:CreditorReferenceID", ics);
        }
        tag(x, "ram:PaymentReference", invoice.getId());
        tag(x, "ram:InvoiceCurrencyCode", currency);
        x.append("<ram:SpecifiedTradeSettlementPaymentMeans>");
        if (directDebit) {
            tag(x, "ram:TypeCode", "59");
        } else if (!credit && pm != null && pm.getDetails() instanceof CreditCardDetails) {
            tag(x, "ram:TypeCode", "48");
        } else if (bank != null && StringUtils.isNotBlank(bank.getIban())) {
            tag(x, "ram:TypeCode", "58");
            x.append("<ram:PayeePartyCreditorFinancialAccount>");
            tag(x, "ram:IBANID", bank.getIban().replaceAll("\\s", "").toUpperCase(Locale.ROOT));
            x.append("</ram:PayeePartyCreditorFinancialAccount>");
            if (StringUtils.isNotBlank(bank.getBic())) {
                x.append("<ram:PayeeSpecifiedCreditorFinancialInstitution>");
                tag(x, "ram:BICID", bank.getBic().trim().toUpperCase(Locale.ROOT));
                x.append("</ram:PayeeSpecifiedCreditorFinancialInstitution>");
            }
        } else {
            tag(x, "ram:TypeCode", "1");
        }
        x.append("</ram:SpecifiedTradeSettlementPaymentMeans>");
        BigDecimal net = amount(invoice.getSubTotal()).abs();
        BigDecimal tax = amount(invoice.getTaxesTotal()).abs();
        BigDecimal total = amount(invoice.getTotal()).abs();
        x.append("<ram:ApplicableTradeTax>");
        tag(x, "ram:CalculatedAmount", money(tax));
        tag(x, "ram:TypeCode", "VAT");
        tag(x, "ram:BasisAmount", money(net));
        tag(x, "ram:CategoryCode", "S");
        tag(x, "ram:RateApplicablePercent", VAT_RATE);
        x.append("</ram:ApplicableTradeTax>");
        if (invoice.getStartPeriod() != null && invoice.getEndPeriod() != null) {
            x.append("<ram:BillingSpecifiedPeriod><ram:StartDateTime>").append(date(invoice.getStartPeriod()))
                    .append("</ram:StartDateTime><ram:EndDateTime>").append(date(invoice.getEndPeriod())).append("</ram:EndDateTime></ram:BillingSpecifiedPeriod>");
        }
        if (!credit) {
            x.append("<ram:SpecifiedTradePaymentTerms>");
            if (invoice.getDaysUntilDue() != null) {
                x.append("<ram:DueDateDateTime>").append(date(invoice.getDaysUntilDue())).append("</ram:DueDateDateTime>");
            }
            if (directDebit) {
                tag(x, "ram:DirectDebitMandateID", ((SepaDetails) pm.getDetails()).getMandateReference());
            }
            x.append("</ram:SpecifiedTradePaymentTerms>");
        }
        x.append("<ram:SpecifiedTradeSettlementHeaderMonetarySummation>");
        tag(x, "ram:LineTotalAmount", money(net));
        tag(x, "ram:TaxBasisTotalAmount", money(net));
        x.append("<ram:TaxTotalAmount currencyID=\"").append(currency).append("\">").append(money(tax)).append("</ram:TaxTotalAmount>");
        tag(x, "ram:GrandTotalAmount", money(total));
        tag(x, "ram:DuePayableAmount", money(total));
        x.append("</ram:SpecifiedTradeSettlementHeaderMonetarySummation>");
        if (credit && invoice.getCreditedInvoiceId() != null) {
            x.append("<ram:InvoiceReferencedDocument>");
            tag(x, "ram:IssuerAssignedID", invoice.getCreditedInvoiceId());
            if (invoice.getCreditedInvoiceIssuedAt() != null) {
                x.append("<ram:FormattedIssueDateTime><qdt:DateTimeString format=\"102\">")
                        .append(DAY.format(invoice.getCreditedInvoiceIssuedAt())).append("</qdt:DateTimeString></ram:FormattedIssueDateTime>");
            }
            x.append("</ram:InvoiceReferencedDocument>");
        }
        x.append("</ram:ApplicableHeaderTradeSettlement>\n");
        x.append("</rsm:SupplyChainTradeTransaction>\n");
        x.append("</rsm:CrossIndustryInvoice>\n");
        return x.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void line(StringBuilder x, int id, String name, BigDecimal quantity, String unit, BigDecimal price,
                             BigDecimal basis, BigDecimal total) {
        x.append("<ram:IncludedSupplyChainTradeLineItem>");
        x.append("<ram:AssociatedDocumentLineDocument>");
        tag(x, "ram:LineID", Integer.toString(id));
        x.append("</ram:AssociatedDocumentLineDocument>");
        x.append("<ram:SpecifiedTradeProduct>");
        tag(x, "ram:Name", name);
        x.append("</ram:SpecifiedTradeProduct>");
        x.append("<ram:SpecifiedLineTradeAgreement><ram:NetPriceProductTradePrice>");
        tag(x, "ram:ChargeAmount", price.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString());
        if (basis != null) {
            x.append("<ram:BasisQuantity unitCode=\"").append(unit).append("\">").append(basis.toPlainString()).append("</ram:BasisQuantity>");
        }
        x.append("</ram:NetPriceProductTradePrice></ram:SpecifiedLineTradeAgreement>");
        x.append("<ram:SpecifiedLineTradeDelivery><ram:BilledQuantity unitCode=\"").append(unit).append("\">")
                .append(quantity.stripTrailingZeros().toPlainString()).append("</ram:BilledQuantity></ram:SpecifiedLineTradeDelivery>");
        x.append("<ram:SpecifiedLineTradeSettlement><ram:ApplicableTradeTax>");
        tag(x, "ram:TypeCode", "VAT");
        tag(x, "ram:CategoryCode", "S");
        tag(x, "ram:RateApplicablePercent", VAT_RATE);
        x.append("</ram:ApplicableTradeTax><ram:SpecifiedTradeSettlementLineMonetarySummation>");
        tag(x, "ram:LineTotalAmount", money(total));
        x.append("</ram:SpecifiedTradeSettlementLineMonetarySummation></ram:SpecifiedLineTradeSettlement>");
        x.append("</ram:IncludedSupplyChainTradeLineItem>\n");
    }

    private static void note(StringBuilder x, String content, String subject) {
        x.append("<ram:IncludedNote>");
        tag(x, "ram:Content", content);
        if (subject != null) {
            tag(x, "ram:SubjectCode", subject);
        }
        x.append("</ram:IncludedNote>");
    }

    /** The electronic address of a party (BT-34, BT-49), EM scheme. */
    private static void email(StringBuilder x, String email) {
        if (StringUtils.isNotBlank(email)) {
            x.append("<ram:URIUniversalCommunication><ram:URIID schemeID=\"EM\">").append(esc(email.trim()))
                    .append("</ram:URIID></ram:URIUniversalCommunication>");
        }
    }

    private static void address(StringBuilder x, String postcode, String street, String city, String country) {
        x.append("<ram:PostalTradeAddress>");
        if (StringUtils.isNotBlank(postcode)) {
            tag(x, "ram:PostcodeCode", postcode.trim());
        }
        if (StringUtils.isNotBlank(street)) {
            tag(x, "ram:LineOne", street.trim());
        }
        if (StringUtils.isNotBlank(city)) {
            tag(x, "ram:CityName", city.trim());
        }
        tag(x, "ram:CountryID", country);
        x.append("</ram:PostalTradeAddress>");
    }

    /** The ISO 3166-1 alpha-2 country code; FR by default (graal invoices in France first). */
    static String country(Company company) {
        String code = StringUtils.trimToNull(company.getCountryCode());
        if (code == null && company.getCountry() != null && company.getCountry().trim().length() == 2) {
            code = company.getCountry().trim();
        }
        return code == null ? "FR" : code.toUpperCase(Locale.ROOT);
    }

    private static String buyerName(InvoicePdfRenderer.Model model, Company buyer, Contact contact) {
        if (buyer != null && StringUtils.isNotBlank(buyer.getName())) {
            return buyer.getName();
        }
        if (contact != null) {
            String name = StringUtils.trimToEmpty(StringUtils.trimToEmpty(contact.getFirstName()) + " " + StringUtils.trimToEmpty(contact.getLastName()));
            if (!name.isEmpty()) {
                return name;
            }
        }
        return StringUtils.defaultIfBlank(model.tenant().getName(), model.tenant().getId());
    }

    /** UN/ECE recommendation 20 unit codes: minute, gigabyte, unit. */
    static String unit(ProductType type) {
        if (type == null) {
            return "C62";
        }
        return switch (type) {
            case INSTANCE -> "MIN";
            case EGRESS, LOGS -> "E34";
            case SUPPORT -> "C62";
        };
    }

    private static String date(Instant instant) {
        return "<udt:DateTimeString format=\"102\">" + DAY.format(instant == null ? Instant.EPOCH : instant) + "</udt:DateTimeString>";
    }

    private static BigDecimal amount(MonetaryAmount amount) {
        return amount == null ? BigDecimal.ZERO : amount.getNumber().numberValueExact(BigDecimal.class);
    }

    private static String money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static void tag(StringBuilder x, String name, String value) {
        x.append('<').append(name).append('>').append(esc(value)).append("</").append(name).append('>');
    }

    private static String esc(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
