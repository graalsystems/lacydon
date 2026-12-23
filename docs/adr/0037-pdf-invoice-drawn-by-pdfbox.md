# ADR 0037 — The PDF invoice is drawn by Apache PDFBox

**Date**: 2026-10-10 · **Status**: accepted (lot L01) · **Scope**:
`backend/app/…/billing/domain/{InvoiceManager,InvoicePdfRenderer}`, `backend/app/pom.xml` ·
**Replaces**: the switching off of generation (R3.1, 2026-09-30, 501 `billing.invoice-generation`)

## Context

Generation relied on iText 8 (AGPLv3), removed on 2026-09-30 for its license; `POST /invoices`
answered 501, downloading an invoice without a document too, and the invoice email left
without an attachment (debt 27). It did not work before either (`sign.jks` store absent).

## Decision

1. **Apache PDFBox 3.0.8** (Apache-2.0, July 2026), not OpenPDF. OpenPDF (LGPL-2.1 / MPL-2.0) would have
   allowed keeping an HTML rendering (Flying Saucer), but the old template was never reviewed in
   production, and PDFBox also brings what is needed to PROVE the rendering: `PDFTextStripper`, which
   reads back the text of the produced PDF in the tests. An Apache-2.0 license, like the rest of the product, and
   a maintained Apache Foundation library. `commons-logging` is excluded (banned by
   the enforcer; `jcl-over-slf4j` replaces it).
2. **An A4 page composed in Java** (`InvoicePdfRenderer`), embedded Metropolis font (OFL, already
   shipped), extra page when lines overflow; a character absent from the font becomes
   `?` instead of breaking the invoice. Content: issuer (`graal.billing.us`), customer (the subscription's
   company, failing that its contact), number, issue and due dates, period, one line per
   priced product, totals excl. VAT, VAT, incl. VAT, payment method, payment reference and bank
   transfer details, late payment notices (art. L441-10 of the French Commercial Code).
3. **Issuance** (`POST /invoices?month=`, platform only) draws the number from the sequence
   `s_billing.identifier` and writes number, invoice, lines and PDF in **one** R2DBC **transaction**: a
   failure consumes no number (continuous sequence, CGI ann. II art. 242 nonies A). A second
   invoice for the same month for the same tenant is refused (400 `INVOICE_ALREADY_EXISTS`).
4. An invoice **without a document** (written before this lot) gets its PDF rendered at first download,
   then kept: the generation 501 disappears.

## Remaining (not done, explicitly)

- The embedded **Factur-X / ZUGFeRD** XML (the old code went through mustangproject) and the electronic
  **signature** of the PDF: to be done before mandatory B2B electronic invoicing
  (French reform, 2026-2027 timetable); the signature will require a certificate coming from the vault.
- Deleting an UNPAID invoice (`DELETE /invoices/{id}`, debt 60) remains possible and leaves
  a gap in the sequence: to be replaced by a cancellation (credit note) before real billing in
  production — a product decision, flagged in the gap register.
