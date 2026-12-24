# ADR 0017 — The old site's redirects live in the site code, not in the ingress

**Date**: 2026-09-27 · **Status**: accepted · **Scope**: `web/apps/site/src/legacy-redirects.mjs`,
`web/apps/site/astro.config.mjs`, `web/apps/site/scripts/gen-nginx-redirects.mjs`, the future
`web/apps/site/docker/`

## Context

`graal.systems` keeps the domain of the old site (WordPress, online until 2024). The Wayback
Machine archived **80 HTML addresses** of it, last capture on 13/10/2024: marketing pages, eight
sector pages, eight blog articles, about thirty documentation pages, plus the WordPress archives
(authors, tags, categories) and two job offers. Without a map, they all
return 404 on the day the site goes back online.

Three mechanisms were possible:

| Mechanism | What it gives | What it costs |
|---|---|---|
| Astro's `redirects` | In static output: one HTML page per entry, with `<meta http-equiv="refresh">`, a `<link rel="canonical">` and an `<a href>` | Not a real 301. On the other hand, the targets become internal links of `dist/` |
| `action.redirect` of the `VirtualServer` | Real 301s, on the ingress side | ~40 prefixed routes in an object that **also** serves the API and the console on the same host ([ADR 0006](0006-console-and-api-on-a-single-host.md)) — two concerns in one file |
| nginx of the site image | Real 301s **and** 410s | A configuration fragment to maintain |

The fact that settled it: **`check-links.mjs` inspects the `href`s of every `dist/**/*.html`**.
An Astro redirect emits an `<a href>` to its target. So, if the map goes through Astro, a
nonexistent target makes `pnpm --filter site test` fail — at build time, not six months later in
production.

## Decision

**A single source, two consumers.** `web/apps/site/src/legacy-redirects.mjs` exports
`REDIRECTS` (61 entries), `EXTERNAL_REDIRECTS` (1) and `GONE` (17).

1. `astro.config.mjs` spreads `REDIRECTS` into its `redirects` key. **It is not the production
   mechanism: it is the check.** And it is also a fallback that works if the ingress is not
   yet wired on go-live day.
2. `scripts/gen-nginx-redirects.mjs` derives from it a `map $uri` block + `return 301` / `return 410`,
   meant for the site image. Redirection belongs to the site image, just as the console's CSP
   belongs to its own.

**The routing rule**: *any old URL whose subject is hidden or removed in v1 points to
`/docs/perimeter`* — the page that says it is absent — and never to a page that
would suggest continuity. The nine tutorials and integrations (Airflow, Jenkins, Azure
DevOps, Azure Data Factory, dbt, Dask, Beam, Debezium, Databricks migration) therefore land there.
This is "saying they are absent is an argument; keeping quiet about them is a bug"
(`strategy/README.md`) applied to routing.

**410 and not 301** for what has no replacement: certification program, investor
relations, "coming soon" page, author, tag and category archives, job
offers, and the "marketing and sales" sector page (which matches no ICP segment
and borders on the "pure BI" anti-profile). Redirecting a page that no longer exists to the home page would
suggest continuity — and "certification" is a word the product does not use.

**302 and not 301** for `/login` → `https://app.graal.systems`: the console is not deployed, and
a 301 is cached permanently by the visitor. To be switched back to 301 after it goes into service.

## Consequences

- Coverage is **measurable**: 80 archived paths, 80 covered. The check is replayed by
  comparing the Wayback Machine's CDX index with the keys of the three tables.
- A renamed target breaks the site build, not production. Verified by deliberately breaking
  an entry: `check-links: 1 broken internal link(s)`.
- `dist/` goes from 59 to 120 HTML pages. That is the accepted cost of the meta-refresh fallback.
- The old WordPress URLs **all** end with `/` while the site is in
  `trailingSlash: 'never'`: the keys of the nginx `map` are regular expressions that
  accept both forms. `/tos`, `/privacy` and `/login` are bare and are listed explicitly.
- Until the site image exists (outside the scope of this workstream), only the
  meta-refresh fallback is active.

## What would change our mind

- **A chart dedicated to the site with its own `VirtualServer`**: the 301s could then live in
  the ingress without mixing the concerns of the API and the console. The nginx fragment would
  however remain the only way to emit a 410.
- **An audience measurement showing that the old site's long tail is zero**: the map could
  then be reduced to the ten addresses that matter and the rest left to fall to `/404`.

## Addendum of 2026-09-28 — site redesign (lot B7)

The site redesign (decisions D1 to D6 of 2026-09-28, ADR 0023 and 0024) creates pages that
did not exist when the map was drawn up. Seven targets are retargeted, one entry is removed;
coverage remains 80 paths out of 80.

| Old URL | Before | After | Why |
|---|---|---|---|
| `/careers` | `/` | *(removed from `REDIRECTS`)* | The `/careers` page exists. A `REDIRECTS` key that is also a page causes an Astro route collision, and nginx would set the 301 before `location /`: the real page would become unreachable |
| `/founders` | `/legal-notice` | `/company` | The Company page carries the history and the executives (D3) |
| `/trust-center` | `/security` | `/trust` | The trust center exists (hub `/trust`) |
| `/projects/healthcare` | `/sectors` | `/sectors/health` | One page per sector |
| `/projects/financial-services` | `/sectors` | `/sectors/insurance` | Ditto. |
| `/projects/defense` | `/sectors` | `/sectors/industry-defense` | Ditto. |
| `/projects/manufacturing` | `/sectors` | `/sectors/industry-defense` | Ditto. |
| `/projects/government` | `/sectors` | `/sectors/public-sector` | Ditto. |

`/projects/gdpr` (→ `/sovereignty`) and `/projects/cybersecurity` (→ `/security`) do not change.
Check: `pnpm -C web --filter site test` (targets are verified by `check-links.mjs`).
