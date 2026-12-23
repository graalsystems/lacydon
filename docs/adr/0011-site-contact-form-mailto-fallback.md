# ADR 0011 — The site contact form goes out as mailto as long as `/api/contact` does not exist

- **Status**: accepted
- **Date**: 2026-09-24
- **Decider**: `site` agent (`web/apps/site` workstream), to be reviewed by Vincent once the API exists
- **Scope**: `web/apps/site` (`/demo` page, "Request a demo" section)

## Context

The relaunch plan (`docs/relaunch-plan.md` §6) asks for a `POST /api/contact` → `POST
/tickets` form, protected by ALTCHA (self-hosted, no reCAPTCHA — sovereignty, P10), with a
`mailto:` fallback that works as of today.

As of 2026-09-24, **nothing has ever started on the backend side** (`docs/handoff/J2.md` §5: "no
complete Spring context, no database connection"). There is no `/tickets` endpoint, no deployed
ALTCHA service, no SSR adapter for `web/apps/site` (the site is built as **static** output,
`astro.config.mjs` declares no `adapter`). Adding a server route
`src/pages/api/contact.ts` with `export const prerender = false` would **break the build**
(Astro refuses on-demand rendering without a configured adapter) — so it is not a
"risk-free" option that could be left in place unplugged.

## Decision

1. The form on the `/demo#contact` page is an HTML `<form>` that is **functional as of today**:
   `action="mailto:contact@graal.systems" method="post" enctype="text/plain"`. No network
   request, no JavaScript required, no third-party service. This is the fallback explicitly asked for by
   the plan, promoted to main path since the target path does not exist yet.
2. The target path (`POST /api/contact` → `POST /tickets`, ALTCHA) is **documented** in a
   `<details>` element under the form, on the page itself, in both languages — not
   hidden, not simulated: the text says explicitly that the API does not exist yet and that this
   form does not call it.
3. No sending is simulated as successful. There is no "your request has been sent" message
   on the site side: the click opens the user's mail client, at which point the site no longer
   has any control.

## Consequences

- When the backend exposes `/tickets` and an SSR adapter (or a separate function) is chosen
  for `web/apps/site`, replace this form with a real `POST /api/contact` call with an
  ALTCHA challenge, keeping the `mailto:` link as a fallback (e.g. if JS is disabled or if the call
  fails).
- `docs/strategy/v1-scope.md` §8 "Divers" already files tickets under **Keep** ("serves the
  site's contact form"): this ADR does not change the product scope, only the
  sequencing of the site's delivery relative to the backend.
- The `/privacy` page (and its translation) explains this choice to the user: the form data
  goes directly from their device to the e-mail address, without transiting through a
  site server.

## Update of 2026-10-06 — the target path exists (SEC-8)

The backend now serves opening a ticket without an account, protected by self-hosted ALTCHA
(`GET /api/v1/tickets/challenge`, `POST /api/v1/tickets?challenge=…`, branch `feat/altcha`). The site
remains static: it is not an Astro `/api/contact` route, it is these two graal-api paths,
served on the **site's host** by its VirtualServer (CSP `connect-src 'self'`, no CORS).

1. With JavaScript, the `/demo#contact` form solves the challenge in the browser (`altcha` widget,
   built into our bundle, SHA-256 worker as a file) and opens an "issue" ticket. Success is
   displayed; nothing is simulated.
2. The `mailto:` remains the **fallback** asked for by the original decision: without JavaScript, or if the challenge or
   the sending fails (API absent, 501, network), the form says so and becomes the `mailto:` again.
3. `/privacy` (FR and EN) describes the new flow: request recorded on our servers, anti-bot
   computation done on the device, without third-party service or cookie.
