# ADR 0098 — Invoice numbering: `GS-<year>-<rank>`, one sequence per issuer, credit notes included

**Date**: 2026-10-27 · **Status**: accepted (Vincent's decision D7, 2026-10-27) · **Scope**:
`backend/app/…/billing/{InvoiceNumber,adapter/IdentifierGeneratorRepositoryAdapter,jdbc/R2DbcIdentifierGeneratorRepositoryAdapterImpl,domain/InvoiceManager}`,
changelog `billing-updates-0.6-numerotation-annuelle` · **Refines**: [ADR 0038](0038-credit-notes-factur-x-signature-sepa.md)
(credit notes in the same sequence), [ADR 0089](0089-usage-billing-in-saas-vcpu-subscription-on-premises.md)
(automatic monthly invoices).

## Context

Until now, invoices and credit notes drew `GS<n>` from a single counter (`s_billing.identifier`, row `invoice`),
through `UPDATE … RETURNING` within the invoice transaction: continuous, without duplicates, but without a year — a rank that
grows indefinitely and does not say when the document was issued. Vincent asks (D7) for a continuous sequence per
calendar year, in the format `GS-2026-0001`, and for the fate of credit notes to be decided.

### What the texts say (read on 2026-10-27)

| Source | What it says | Read |
|---|---|---|
| CGI, ann. II, art. 242 nonies A, I-7° | "a unique number based on a chronological and continuous sequence" | **Not read on Légifrance** (pages not found or 404 through the reading tool); text quoted by BOFiP §70 below |
| [BOFiP BOI-TVA-DECLA-30-20-20-10-20131018](https://bofip.impots.gouv.fr/bofip/140-PGP.html), §70 | restates the 7°: unique number, chronological and continuous sequence | yes, version in force displayed: 18/10/2013 |
| same, §80 | numbering "by separate series where the conditions of exercise of the taxable person's activity justify it" | yes |
| same, §90 | each series: chronological "as issuance proceeds", continuous, and "two invoices issued in the same year cannot bear the same number"; distinct prefix advised per series | yes |
| same, §100 | examples of justification: several invoicing sites, several categories of customers with different rules, mixed issuance modes (self-billing, electronic, paper) | yes |
| same, §110 | customers established in several States "do(es) not, in principle, justify by itself" a series **per customer** or per State | yes |
| same | does not deal with credit notes | yes |
| CGI art. 289, I-5 | a corrective document that refers to the initial invoice precisely and unambiguously is treated as an invoice | **Not read on Légifrance**; read in commentaries ([ma-invoice-electronic.org, avoir ou rectificative](https://ma-facture-electronique.org/types-de-facture/avoir-ou-rectificative/), [legalplace.fr](https://www.legalplace.fr/guides/facture-erronee/)), hence to be confirmed |
| [ma-facture-electronique.org, numbering](https://ma-facture-electronique.org/types-de-facture/numerotation-des-factures/) (updated 06/10/2026) | annual reset to zero accepted if the year appears in the number; credit notes in the main sequence OR in a dedicated prefixed series, with no basis cited | yes (secondary source) |

## Decision

1. **Format** `GS-<year>-<rank>`, rank on at least four digits (`GS-2026-0001`; `GS-2026-10000` beyond,
   never truncated). The year is that of the **printed issue date**, in UTC like all the dates of the
   invoice (PDF, Factur-X). The rank restarts at 1 every 1 January: the year in the number is enough for two
   documents issued in the same year never to have the same number (§90), and for no number to repeat from
   one year to the next.
2. **Credit notes in the SAME sequence** (`GS-2026-0043` cancels `GS-2026-0042`), no `AV-` series:
   - a credit note is treated as an invoice (art. 289, I-5): it needs a number from **the**
     chronological and continuous sequence; a single sequence satisfies it unconditionally;
   - a separate series must be **justified by the conditions of exercise of the activity** (§80) and used
     in accordance with its justification; the examples of §100 do not cite the type of document. An `AV-` series
     would probably be accepted, but it would rest on a justification BOFiP does not give: a needless
     risk;
   - the nature of the document remains readable without a prefix: title "Credit", mention "Annule la facture …",
     Factur-X `TypeCode` 381 (380 for an invoice), `kind = credit_note` in the API;
   - this is already the rule of ADR 0038: keeping it avoids changing practice in the middle of the year.
3. **One sequence per ISSUER, not per tenant.** The issuer is the operator of the instance (the vendor in
   SaaS, the operator at a self-hosted customer's); tenants are its customers. §110: a series per customer
   is not justified in principle. One instance = one database = one sequence.
4. **Concurrency**: `SELECT … FOR UPDATE` on the row `invoice` (the old counter, frozen, which now only serves
   as a lock), clock read UNDER that lock, then `INSERT … ON CONFLICT DO UPDATE … RETURNING` on
   `invoice:<year>` — within the transaction that writes the invoice, its lines, its signed PDF (and, for a credit note,
   the canceled invoice). The lock holds until commit: two simultaneous issuances are served one after
   the other (no duplicate), in the order of their dates (chronological), and a rollback returns the rank (no gap).
   Rejected: `MAX()+1` (two readers read the same maximum); PostgreSQL `SEQUENCE` (`nextval` is not
   returned on rollback: gap). Accepted cost: the instance's issuances are serialized during PDF rendering
   (a few hundred milliseconds) — once per tenant and per month.
5. **Documents already issued: unchanged.** An issued number is printed, signed (PAdES), sent and serves as a bank
   transfer reference: it is not rewritten. So that the migration year remains continuous, its sequence **resumes the
   previous counter** if documents of that year exist (otherwise it starts from 0). Measured on 2026-10-27
   read-only: **dev** `GS1`…`GS10` (5 invoices, 5 credit notes, all 2026, counter 10) → first new number
   `GS-2026-0011`; **prod** no invoice, counter 0 → `GS-2026-0001`.

## Consequences

- Contract unchanged: `Invoice.id` is already a free string; only the form of its value changes.
- A `GS-YYYY-NNNN` number fits in SEPA identifiers (`EndToEndId` = number + 8 characters, 35 at most,
  hyphen allowed) and in PDF file names.
- Console, MCP, website and docs show the new format; earlier invoices remain displayed as they are.
- Evidence: `InvoiceNumberSequenceOnPostgresTest` (real PostgreSQL: 24 simultaneous issuances → 0001…0024 in
  date order; rollback under concurrency → no gap; change of year; dev and prod migration),
  `InvoiceGenerationTest` (printed number and in the Factur-X), `BillingPaymentFlowContextTest` and
  `BillingCreditNoteSepaContextTest` (real context: format, credit note at the next rank of the same year).
- **Not verified**: the text of art. 242 nonies A and of art. 289 on Légifrance (quoted by BOFiP and by
  commentaries); a chartered accountant's opinion on resuming the counter in the migration year (conservative
  choice: no gap, no number rewritten).

## What would change our mind

- An opinion from the tax administration or a chartered accountant requiring a separate series for credit notes: the series
  `AV-<year>-<rank>` would be set on the same mechanism (a `credit-note:<year>` key under the same lock), from
  the following 1 January — never in the middle of the year.
- Several issuers in one instance (a SaaS instance that would invoice on behalf of several
  companies): one sequence per issuer, with its own prefix (BOFiP §130 for the agent).
- An issuance volume that would make serialization costly: drawing the number after PDF rendering is not
  possible (it is printed and signed); the signature would have to be taken out of the transaction.
