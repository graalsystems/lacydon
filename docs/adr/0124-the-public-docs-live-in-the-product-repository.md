# ADR 0124 — The public docs live in the product's repository, and are published only on graal.systems

**Date**: 2026-11-27 · **Status**: accepted (Vincent's decision of 2026-11-27: "the docs should
only be on the main site", for all graal products) · **Scope**: `docs/site/` (new),
website repository `graalsystems/website` (`docs-sync` bot)

## Context

graal ships several products — graal Data Platform (this repository, Lacydon) and graal Agentic Platform
(Tranibor, another repository) — and will ship others. Their public documentation is read at
graal.systems/docs. Until now, the Data Platform's was written **in the website repository**
(`src/content/docs/docs/data-platform/**`), far from the code it describes; the Agentic Platform's
came from its repository, copied by hand; and the Agentic Platform published a second copy elsewhere.

## Decision

1. **A product's public docs live in the product's repository**, in `docs/site/`. For the Data
   Platform: `docs/site/fr/`, `docs/site/en/` (Starlight pages, same file name in both
   languages) and `docs/site/sidebar.json` (the sidebar), described in `docs/site/README.md`.
2. **They are published only on graal.systems**, under `/docs/<product>`, by the website repository.
3. **Transport is automatic.** The `docs-sync` bot of the website repository copies `docs/site/` at
   the tag of the product's latest release — or, as long as the product has no release, at the
   latest commit of its main branch — checks the site and opens a PR. It reads this repository, private,
   with a read-only token.
4. The **offer** pages (editions, examples) remain written by the website: `sidebar.json` references them
   with `"site": true`.

## Consequences

- A fix to the docs is made here, in the PR that changes the behavior they describe.
- A page added here without its English mirror, or a `sidebar.json` entry without a page, blocks the bot's
  PR (check of the website's `scripts/sync-product-docs.mjs`), not production.
- The Data Platform's first release tag will move the bot from the branch to the
  tags, and will open the archived versions of the docs.
