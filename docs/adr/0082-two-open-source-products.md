# ADR 0082 — graal publishes two open-source products: the Data Platform and the Agentic Platform

**Date**: 2026-10-19 · **Status**: accepted (Vincent's decision of 2026-10-19) · **Scope**:
`web/apps/site/**` (pages, public documentation, `llms.txt`), `docs/strategy/`,
public sales material · **Replaces**: decision 10.1 of
`positioning.md` §10 (proprietary license with escrow, or
open-core) and the AGPL-3.0 fallback of the 02/10 plan §13

## Context

Until 19/10, the website presented **one** data & AI platform, in which AI agents were only
a function (the MCP server). Yet the 02/10 plan described two products — graal for
data, Choregos for agent governance — "which share identity (Keycloak), audit and
installation conventions, without merging code" (§7), and an open-source path decided on
02/10 (§13), whose license remained open.

On 19/10, Vincent reread `https://graal.systems/` and decided, on five points: the website "describes
the Temporal product too closely on some aspects"; the home diagram "does not describe a complete
agentic and AI platform"; the console screenshot is out of date; `console.graal.systems` does not
answer; and "graal.systems publishes two products: data platform and agentic platform,
independent but complementary, both open source under Apache 2.0". He added: a link to
log in to the platform, menus that are not both a link and a submenu, and
"graal vs Databricks", "graal vs Cloudera"… pages under the platform menu.

## Decision

1. **Two products, one brand.** graal (GRAAL.SYSTEMS SAS) publishes:
   - **graal Data Platform** — from the source to the model in production: connectors, low-code
     pipelines exported as code, orchestration and compute, lakehouse and SQL, notebooks, ML and
     generative AI, governance, and an MCP server that lets agents drive it;
   - **graal Agentic Platform** — AI agents that move company processes forward
     under measured guarantees: workflows of agents and people, any agent,
     guarantees that refuse, re-authenticated human validation, sandbox and per-run budget,
     tool catalog, evidence and audit.
2. **Independent**: each one is installed, used and bought on its own. **Complementary**: the
   agents of the Agentic Platform drive the Data Platform through its MCP server, under a service account
   limited to one project; a data change proposed by an agent goes through a governed workflow
   before being applied; both share the company's SSO and the same audit and installation
   conventions.
3. **Both are open source, under the Apache 2.0 license.** The website says so on the home page, the
   product pages, pricing and the FAQ.
4. **Commercial consequence**: there is no "license" anymore. What is sold: the 8-week
   pilot, the **vendor subscription** (support, security fixes, qualified updates,
   signed images), per vCPU, unlimited users, and graal Services. **The price remains a
   hypothesis** (rule 3 of the website): the subscription replaces the license word for word, without an amount, and
   awaits Vincent's validation (§ What remains open).
5. **The website** follows, in the same pass: a "Products" menu (the two products and their pages, then
   a row of comparisons), dropdown menus that are no longer links, the "AI agents" box
   removed from the mega-menu, an `/agentic-platform` page, `/comparison/<competitor>` pages, a
   "Sign in" link to `https://app.graal.systems`, a hero and home diagram showing the two
   products, and the "a node fails, the pipeline recovers" demo — modeled on Temporal's home page
   (code in language tabs, timeline of events, retry) — replaced
   by that of a data change carried by an agent and governed end to end.
6. **The website names neither Choregos, nor the Varga Foundation, nor Temporal.** "Choregos" is a trademark
   of the Varga Foundation ([`TRADEMARK.md`](https://github.com/VargaFoundation/choregos/blob/main/docs/TRADEMARK.md));
   publicly linking the Agentic Platform to that name is a decision for Vincent, not a side effect
   of a content pass. The historical operator remains absent (D1, ADR 0023).
   **Decided on 2026-11-05 (Vincent)**: the public name remains **"graal Agentic Platform"**, under the graal brand only;
   no separate brand, no "built on Choregos". Choregos remains an internal name (repository, code):
   `web/apps/site/scripts/check-banned-terms.mjs` keeps refusing it on the website. Choregos's Apache 2.0 license
   requires its `NOTICE` in the distribution, not its name in the messaging.
7. **The gap register is extended**: family **F11** (Agentic Platform, state measured in the Choregos
   repository) and family **F12** (open source and distribution). D4 applies to both products:
   each displayed function has its line.

## What remains open (Vincent's actions)

| # | Item | Why it is up to Vincent |
|---|---|---|
| 1 | **Publish the Data Platform code**: public repository, Apache 2.0 `LICENSE` and `NOTICE`, audit of dependency licenses, fresh history without `docs/security/`, `docs/review/`, `docs/handoff/` or the operator-specific configuration. As of 19/10, the repository is **private** and has no license file | Legal act (rights holder) |
| 2 | ~~**Public name of the Agentic Platform**~~ — **decided on 2026-11-05**: "graal Agentic Platform", under the graal brand (§6) | — |
| 3 | **The subscription**: unit (vCPUs of both products?), thirdparty, what support includes | Price list (decision 10.3, still open) |
| 4 | **The architecture decision of 23/10** (plan §13: two products linked by contracts, or a single foundation) | It does not change the presentation as two products; it changes what the register measures |

## Consequences

- `positioning.md` gains a §0 "The two products" (names,
  promises, capabilities, complementarity, license, offering), authoritative for the website; §6, §7.3 and
  §10.1 are updated.
- `gap-register.md`: families F11 and F12.
- `web/apps/site/CLAUDE.md`: site map, rules (two products, sign-in link, console
  host, vocabulary to avoid).
- The production console is served on `app.graal.systems` (`deploy/graal/values-prod.yaml`):
  the website's screenshot frames and the documentation no longer show `console.graal.systems`, a name
  that no VirtualServer serves.

## What would change our mind

- A contrary legal opinion on publication (ownership of rights, dependency licenses):
  the website would go back to "open source" without naming the license, until the point is lifted.
- A buyer who asks for the code of a platform advertised as "open source" before it is published:
  it is the same risk as D4's, and the same answer — publish, or remove the mention.
