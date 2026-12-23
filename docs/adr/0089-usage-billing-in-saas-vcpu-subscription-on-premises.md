# ADR 0089 — A single usage engine, two models: usage-based billing in SaaS, per-vCPU subscription and internal chargeback at the customer's

**Date**: 2026-10-26 · **Status**: **accepted** (Vincent's decision, 2026-10-26: "in SaaS we must bill by
usage, but in a deployment at the customer's it is per vCPU, but they can charge it back internally") · **Decides**:
decision 10.3 on the unit (`docs/strategy/positioning.md` §6) · **Refines**: [ADR 0036](0036-manual-payment-provider-by-default-stripe-optional.md),
[ADR 0053](0053-usage-metrics-and-opentelemetry-traces.md), [ADR 0082](0082-two-open-source-products.md) (the vendor
subscription) · **Delivered**: #305, #325, #326, #331, #333 (2026-10-26).

## Context

graal inherits from the old SaaS a usage and cost engine: at the end of a run, `EventManager.createInstanceUsage`
writes instance minutes (`s_billing.usage`); `CostManager` prices them against a price list
(`s_billing.price`, MONTHLY price of an instance type ÷ 43,200 minutes); `InvoiceManager` draws a monthly invoice
from it (PDF, Factur-X, PAdES, Stripe optional). The announced offering, however, is an **annual per-vCPU
subscription** "without usage-based billing" (website, Pricing page; positioning §6). The two did not match, and the engine
had defects that made its amounts wrong (found on 2026-10-26 on `main`):

- the duration starts at **launch** (`run.created`): queue, image pull and `Pending` are counted (×3
  for 10 min of waiting and 5 min of compute);
- a **canceled** run writes no usage;
- a run's usage does not carry its **workflow**: `GET /costs?for=workflow` is empty;
- a serving **endpoint** is only counted when it is deleted;
- `GET /costs` throws on a `SUPPORT` usage.

In prod (graal.systems), as of 2026-10-26: **0 invoices issued, 0 prices in the list**, 1 usage line. Changing the
computation affects no existing invoice.

## Decision

1. **A single usage engine, correct in both modes.** Usage is written the same way everywhere. A workload's
   billable duration runs from its **actual start** (first time it enters execution) to its end, cancellation
   included; a workload that never started does not count. Long-running workloads (managed workspaces, endpoints,
   warehouses and streams) are **closed by period**, at least at each stop and at each change of month. Usage carries
   its attachment dimensions (project, job, run, workflow, workflow run, workspace, endpoint).
2. **The unit is what is ALLOCATED, not consumed.** We count what is reserved on the cluster (instance type × minutes,
   hence allocated vCPU and memory), like a cloud provider. MEASURED usage (ADR 0053: CPU and memory
   actually consumed) does not enter the amount; it is shown alongside, as a **utilization rate**, to
   spot waste ("8 vCPUs reserved, 1.2 used").
3. **The mode is a deployment setting**: `graal.billing.mode` (`GRAAL_BILLING_MODE`, `chart` value
   `billing.mode`).
   - **`saas`** (graal.systems, operated by the vendor): **usage-based billing** of each tenant at the vendor's
     price list. Monthly invoices issued **automatically** (leader sweep, once the month is closed), in addition to
     `POST /invoices`; manual payment by default, Stripe optional (ADR 0036). Prices are set by
     the platform administrator (the vendor).
   - **`self-hosted`** (default of the chart and of the open image): the customer pays the vendor an **annual per-vCPU
     subscription** (ADR 0082), invoiced **outside the product**. The engine serves **internal chargeback**: the platform
     administrator (the customer) sets THEIR internal price list, and costs per project, job, workflow and workspace
     can be read and exported as today. The vendor's invoice writes
     (`POST /invoices`, sending, Stripe) answer **501 `feature_disabled`**; no invoice is issued in the
     vendor's name from a customer installation.
4. **The subscription unit is the vCPU of the execution quota** (the CPU quota of the runs namespace, `graal-run`
   by default): capped, measurable, verifiable by the customer. An administration page shows the subscribed vCPUs,
   the quota and the peak actually allocated over the period. Thirdparty and amounts remain commercial
   hypotheses (positioning §6).
5. **What is not billed as long as it is not measured**: outbound traffic (`EGRESS`, F8.13) and storage
   (`LOGS`) have no measurement; no usage is invented for them. Runs on an edge device are not
   billed (customer hardware).

## Consequences

- A SaaS tenant sees before the end of the month what they will pay (costs of the current month, same computation as the invoice);
  an installed customer sees what each department or project has consumed, at their own price list.
- The default is `self-hosted`: an installation drawn from the open image never issues an invoice in the
  vendor's name, even if someone fills in the price list.
- Invoice numbering (debt 60 of `backend/CLAUDE.md`) must be decided before the first SaaS invoice.
- The website (Pricing page, fr/en) and positioning §6 now describe both models: usage-based in SaaS, per
  vCPU in installations, internal chargeback included. Amounts remain hypotheses; each displayed function
  keeps its line in the register (doctrine D4, ADR 0023).
- The computation changes for future usage only; usage already written is not recomputed.

## Workstreams

| # | Workstream | Status |
|---|---|---|
| 1 | Correct computation: actual start, canceled runs, workflow, closing by period, `SUPPORT` | **delivered** (#325, 2026-10-26): `run.started_at`, cancellation billed once, `workflow_id`/`workflow_run_id`, `UsagePeriodCloser` (closing on the 1st of the month), 10 s SMTP timeouts |
| 2 | `graal.billing.mode` (`saas` / `self-hosted`), 501 for invoice writes in `self-hosted`, chart value (`saas` in graal.systems prod) | **delivered** (#331, 2026-10-26): 13 operations at 501 `billing.editor-invoicing`, list in `backend/CLAUDE.md` |
| 3 | Automatic monthly invoices in `saas` (leader, closed month, idempotent) | **delivered** (#331, 2026-10-26): `MonthlyInvoiceIssuer`, on the 1st from 2 am UTC, unique index per tenant and per month. **Turned off on dev and prod** (`billing.invoices.autoEnabled: false`) until legal numbering (debt 60) and the SaaS price list |
| 4 | Utilization rate (measured ÷ allocated) in costs and the console | **delivered** (#333, 2026-10-26): 7 additive fields of `ProjectCost` (`GET /costs/projects`), attachment workload by workload (run, workspace, endpoint), "Utilization" column of the console, `get_costs_by_project` of the MCP — method and limits in `backend/CLAUDE.md` |
| 5 | "Subscription" page (subscribed vCPUs, quota, allocated peak) in `self-hosted` | **delivered** (#333, 2026-10-26): `GET /subscription-usage` (platform only, 501 `billing.vcpu-subscription` in `saas`), `graal.billing.subscription.vcpu` (chart `billing.subscription.vcpu`), page `/$tenant/subscription` |
| 6 | Website (Pricing fr/en), positioning §6, register (F8.12, F12.10) | **delivered** (#326, 2026-10-26): F12.14, F12.15, F12.16 added |
