# ADR 0122 — White label before sign-in, and uploaded logo served by the console

**Date**: 2026-11-17 · **Status**: proposed · **Scope**: backend (system, security, additive contract),
console (sign-in, title, favicon, white label) · **Completes**: F9.11 (white label, custom domain).

## Context

On a tenant's custom domain (`data.client.com`), a visitor saw the graal brand until they
signed in: the brand was only read through `GET /style`, which requires a token. Second observation: the console's
CSP (`img-src 'self' data: blob:`, `http-default.conf.template`) blocks any `logo_url` from another host, so
the logo did not show in any deployed environment (the e2e test passed with a `https://cdn…` logo served by
Playwright, outside the CSP). Finally `index.html` hard-coded `<title>graal</title>`.

## Decision

1. **The CSP does not move.** The logo becomes graal data: `PUT /style/logo` (body = the image, PNG or SVG,
   256 KiB at most, tenant administrator) and `DELETE /style/logo`, stored in `s_system.style_logo`
   (bytes, type, SHA-256). Separate table: `GET /style` does not grow.
2. **Served same-origin**: `GET /api/v1/brand/{tenant}/logo`, public (key = tenant id, hence the
   same path before and after sign-in), `nosniff`, its own CSP (`default-src 'none'; sandbox`), `ETag` =
   SHA-256, `Cache-Control: public, max-age=300`. On a custom domain, the chart already exposes `/api`: the
   relative path passes the CSP.
3. **Strict validation** (`LogoValidator`): PNG = signature, IHDR, sides ≤ 2048 px; SVG = well-formed XML WITHOUT
   DOCTYPE (XXE, billion laughs), `svg` root in the SVG namespace, no `script`, `foreignObject`, `image`,
   `animate*`, `style` with `@import` or external `url()`, no `on*` attribute, no `href` other than `#fragment`, no
   processing instruction. A refused SVG is a `400 STYLE_INVALID` that says why; nothing is written.
4. **`logo_url`** accepts an https URL (compatibility) OR the path of THE tenant's logo; the path of another
   tenant is refused. The upload sets `logo_url = /api/v1/brand/<id>/logo?v=<sha16>` (the `v` busts the cache).
5. **Before sign-in**: `GET /domains/{host}` gains an additive `brand` object (`brand_name`, `primary_color`,
   `logo_url`), omitted if empty. An external URL never appears there; no other `metadata` key
   (`login_theme`, legacy keys) comes out.
6. **Console**: `main.tsx` reads the host's brand BEFORE the first render (bounded to 2.5 s, any failure leaves the
   graal brand) and sets color, `document.title` and favicon; the sign-in page shows the tenant's logo and name.
   `brandingOf` only displays a same-origin logo. The favicon theme no longer replaces a brand's one.

## Consequences

- An https `logo_url` set before this change is no longer displayed (it already was not under CSP); it remains
  accepted so as not to break an existing PATCH, and the screen invites uploading.
- The public lookup exposes a tenant's name, color and logo to anyone who knows its domain: that is the goal, and
  these are brand data, not sensitive.
- A tenant's SVG is served from the console's origin: hence the `sandbox` + `default-src 'none'` of the
  response and the allowlist above; an `<img>` does not execute an SVG's scripts anyway.

## Rejected

- Widening `img-src`: opens the console to any host chosen by a tenant administrator.
- Logo as base64 in `metadata`: weighs down `GET /style` and JSON Patch.
- Per-tenant Keycloak theme, full runtime themes: out of scope (the Keycloak login theme remains
  `login_theme`).

## Not verified

Real rendering on a deployed custom domain (chart, certificate); Playwright journey of the branded
sign-in page (see the PR).
