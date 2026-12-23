# ADR 0024 — "Graphite" art direction: a single theme, Geist, dark by default

**Date**: 2026-09-28 · **Status**: accepted · **Scope**: `web/packages/tokens/**`, console theme
(`web/apps/console/src/theme/**`), `web/apps/site`, `web/tools/keycloak-theme/**`, `deploy/keycloak/theme/**`

## Context

Three directions had coexisted since J1: `or` (A), `ultraviolet` (B) and `signal` (C). `or` prevailed
by default. `DEFAULT_THEME = 'or'` dates from the first commit (24/09), and the heading "Design (validated on
J2)" of `docs/relaunch-plan.md` was written on J1. No record documents a decision, and the console
still offered all three directions to its users.

On 28/09, Vincent judged the direction "very Claude", old-fashioned: the font does not feel tech, and the
brown and gold tones do not suit an AI company. The benchmark of the same day (29 sites sampled from
their HTML and CSS) measured it:

- the light background `#FBFAF7` is at ΔE 0.4 from Anthropic's ivory `#faf9f5`, hence indistinguishable;
- the gold `#EDB345` is at ΔE 2.5 from its "pencil" `#f0ac54`;
- the Instrument Serif headings play the role of Anthropic Serif;
- the Keycloak theme named its fonts without shipping them: the login page rendered in Georgia.

Three directions were proposed: Cyanotype (blue ink, engineering blueprint), Graphite (operator
console) and Polar night (sovereign perimeter). **Vincent chose Graphite.**

## Decision

1. **A single brand theme, `graal`**, in two modes, **dark by default**. The `data-theme` mechanism
   is kept for per-tenant white-labeling. The `or`, `ultraviolet` and `signal` themes are
   removed (they remain in git history), and the console now only offers light, dark or
   system.
2. **Graphite palette.** Contrasts computed on 2026-09-28:

   | Role | Dark | Light | Contrast on background (dark / light) |
   |---|---|---|---|
   | Background | `#09090B` | `#FAFAFA` | — |
   | Body text | `#EDEDEF` | `#0B0B0D` | 17.0 / 18.8 |
   | Primary buttons | monochrome | monochrome | — |
   | `signal` chartreuse | `#C5F23E` | flat fill `#C5F23E`; text `#4B6E00` | 15.3 / 5.7 |
   | `agent` purple | `#A78BFA` | `#6D3FE6` | 7.3 / 5.7 |

   - Primary buttons are white in dark mode and black in light mode.
   - `signal` is a **new token family**. It is used for live indicators, focus (`ring`),
     selection and the logo mark.
   - `agent` remains reserved for AI agents.
   - Warning stays **orange** (`#FF9F43` / `#B04A00`) and is never confused with `signal`.
3. **Typography**: Geist Variable for headings, body and interface, Geist Mono Variable for
   code, identifiers and figures (`@fontsource-variable/geist` and `geist-mono` 5.3.0,
   OFL-1.1, self-hosted). Inter, JetBrains Mono and Instrument Serif are removed. There is no
   serif anywhere anymore.
4. **Reasons specific to graal**:
   - the logo mark in signal;
   - the stream of MCP tool calls in mono, always marked "Agent" (glyph **and** label);
   - the "live" dot;
   - 1 px borders and no shadow in dark mode;
   - no purple gradient, no glow, no 3D.

## Consequences

- **Tokens**: `tokens.css`, `themes.ts`, `fonts.css`, `base.css` and the favicons change.
  `contrast.test.ts` gains a test that checks every dark token is redefined in light mode. It closes off
  the silent inheritance of a forgotten token.
- **Console**: `theme-provider.tsx`, the user menu, the ⌘K palette and the login pages
  change, as do the e2e tests that looped over three themes.
- **Site**: the hard-coded `'or'` values disappear, the 36 `font-serif` are replaced, and the allow
  list of `copy-screenshots.mjs` moves to `graal-*`.
- **Keycloak**: Graphite colors, woff2 shipped in the theme and mounted by the chart.
- **Screenshots**: those of the design lab, the routes and the login are regenerated; those of
  the old direction are deleted.
- **Risk**: the recipe resembles that of Vercel and Linear. The reasons of point 4 are what
  sets it apart; they must be upheld on every screen.

## What would change our mind

- Vincent's feedback at the checkpoint (site home page, screenshots of the console and the login).
- A legibility flaw of Geist in the console tables at 13 px.
- A white-label customer who requires a light mode by default: `data-theme` allows it without reopening
  this record.
