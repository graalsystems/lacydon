# ADR 0036 — Payment goes through a "provider" port: manual by default, Stripe optional

**Date**: 2026-10-10 · **Status**: accepted (lot L01, Vincent's request of 10/10: a feature that
depends on an optional external service has a default implementation that works without it) ·
**Scope**: `backend/app/…/billing/{adapter,domain,payment,api}`, contract (`/stripe/*`,
`PATCH /transactions/{id}`), chart (`api.secretEnv`, `api.billing`) · **Replaces**: the decision to
keep `/stripe/*` at 501 (debt 60 of `backend/CLAUDE.md`, 2026-10-06)

## Context

Stripe was removed in C6 (`stripe-java` and `stripe-billing-repository`, commit `54488856`). Since then:
`GET /stripe/public-key` and `POST /stripe/create-setup-intent` answered 501 through the contract
fallback; the two ports `RemotePaymentMethodRepositoryAdapter` and `RemoteTransactionRepositoryAdapter`
answered 501 through `DisabledAdapters`; a SEPA, card or PayPal payment method could not
be registered (it required a Stripe identifier); a transaction stayed `scheduled`
forever; nothing marked an invoice paid outside a Stripe webhook that no longer existed. And
`POST /transactions` checked no permission.

## Decision

### 1. One port, two adapters

`PaymentProviderAdapter` (package `billing.adapter`) replaces the two `Remote*` ports:
`configuration`, `createSetup`, `register` (verify and mask a payment method BEFORE
writing it), `detach`, `charge`, `parseEvent`. `PaymentProviders` (domain) chooses: **Stripe if it is
configured, otherwise the manual provider**, for NEW payment methods; a method already
registered stays with the provider that registered it (`payment_method.provider`).

### 2. The MANUAL provider, always present, without any external service

- **Declared SEPA direct debit.** `POST /stripe/create-setup-intent` draws a unique mandate reference
  (RUM, `GRAAL-` + 16 characters) recorded `pending` in `s_billing.sepa_mandate`; the console
  displays the mandate (creditor, creditor identifier, RUM); `POST /paymentmethods` (`sepa`, IBAN, holder,
  `remote_payment_method_id` = the RUM) signs it: IBAN verified (ISO 13616, modulo 97) then **sealed**
  by the tenant vault (ADR 0015) — only the masked IBAN goes into the payment method —,
  timestamp, `X-Real-IP` and browser of the signer (the proof of consent). A RUM is only signed
  once, and only by the tenant that drew it. Deleting the payment method **revokes**
  the mandate (never erased: it is a supporting document).
- **Bank transfer.** An `in_person` method: the transaction awaits the transfer, whose reference is the
  invoice number, printed on the PDF with the operator's bank details (ADR 0037).
- Card and PayPal require Stripe: 400 `PAYMENT_PROVIDER_UNSUPPORTED`.
- **Settlement by hand**: `PATCH /transactions/{id}` (contract addition, `updateTransaction`),
  platform administrator only, `replace /status` → `succeeded` | `failed`, only from
  `scheduled` | `pending` and outside Stripe (conditional write: two concurrent settlements make
  only one). `succeeded` marks the invoice `PAID` and sends the invoice email, PDF attached.

### 3. The STRIPE provider, when `GRAAL_STRIPE_SECRET_KEY` is set

REST client written on the reactive `WebClient`, **not `stripe-java`**: the library weighs 20 MB in
33.x (6.8 MB in 20.x, removed in C6 for its weight), is blocking only, and is only configured (key,
API root) through process statics — a fake test server there would be global to the JVM.
Graal uses only six calls: customer lookup/creation (metadata `tenant_id`), SetupIntent,
reading and detaching a PaymentMethod, PaymentIntent confirmed off session (idempotency key =
the transaction). Pinned API version (`Stripe-Version: 2024-06-20`). A `pm_…` method must
belong to the tenant's Stripe customer (otherwise 400). Webhook `POST /stripe/webhook` (contract
addition, `stripeWebhook`, public): `Stripe-Signature` verified (HMAC-SHA256 of
`t.body`, 300 s tolerance, constant-time comparison), `payment_intent.succeeded` /
`payment_failed` settle the transaction found IN the metadata's tenant. Without Stripe:
501 `billing.stripe` — this is the only 501 response left, and it does not concern the default
path.

### 4. Contract (additive, `NON_EMPTY`)

`PaymentProviderConfiguration`, `BankTransferCoordinates`, `PaymentSetup` (responses of `/stripe/*`,
same properties as before plus `provider`…), `Transaction.payment_reference` (+ `payment_method_id`,
`initiator`, already emitted), `SepaDetails.{holder_name, mandate_reference, mandate_signed_at}`,
`POST /invoices?month=YYYY-MM`. The paths keep the `/stripe/*` name inherited from the legacy code:
renaming them would be a breaking change.

## Consequences

- No more payment 501 on the default path; `DisabledAdapters` no longer has a billing
  stub.
- `POST /transactions` requires `/tenant/admin` (before: any tenant token).
- The console can declare a SEPA mandate and a bank transfer. The Stripe card form (Stripe.js)
  is **not** written: it would require opening the console's CSP to `js.stripe.com` — to be done the
  day an operator configures Stripe.
- The MCP server gains six READ billing tools (`list_invoices`, `get_invoice`,
  `list_transactions`, `get_transaction`, `list_payment_methods` — IBAN re-masked —,
  `get_payment_provider`): 64 tools, none writing. Amends the count of ADR 0033 (58), which
  had been set by Vincent: to be validated by them like the previous one.
- The manual SEPA direct debit is presented by the operator to their bank (SEPA file outside graal);
  graal does not yet emit the `pain.008` file.

## What would change our mind

A second provider (GoCardless, Mollie…): it would take its place behind the same port.
