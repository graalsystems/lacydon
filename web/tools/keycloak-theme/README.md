# `web/tools/keycloak-theme` — the `graal` login theme

A **colors-only** Keycloak theme: it extends `keycloak.v2` (PatternFly 5, Keycloak 26) and
redefines no `.ftl` template and no `kc*` class. **"Electric night"** direction (2026-10-02), dark, the same
as the console's login page: grainy aurora, square corners, card with an offset shadow, main
button in an indigo gradient in Geist Mono.

The theme is **generated** by `graal-outputs keycloak` (`@graalsystems/outputs`, devDependency of `web/package.json`):
`node web/tools/keycloak-theme/gen.mjs` rewrites it from the `graal-night` theme (`graal.css`, including the
`<graal-tokens>` block, `theme.properties`, the two logos, Geist and Geist Mono as latin woff2 OFL-1.1) and
copies into it the `graal/login/messages` messages (`fr`, `en`), the only file to edit by hand. `gen.mjs --check`
writes nothing and fails if `graal/` diverges; `sync-to-chart.sh --check`, hence `deploy/check-charts.sh`, calls it.
The binary is the one in `web/node_modules/.bin` (`pnpm -C web install` first); `GRAAL_OUTPUTS_BIN` designates
another one. The comments in `graal.css` and `theme.properties` are those of the package's template (in English):
do not edit them here. Geist and Geist Mono are **shipped** in `login/resources/fonts/`: no remote font or
script (sovereignty: nothing leaves the workstation during login).

After any change: `node web/tools/keycloak-theme/gen.mjs && web/tools/keycloak-theme/sync-to-chart.sh`
(the latter copies the theme into the chart and updates the `graal.systems/theme-sha` fingerprint in
`deploy/keycloak/values.yaml`).

| Where                         | How the theme gets there                                                                                                                |
| ----------------------------- | --------------------------------------------------------------------------------------------------------------------------------------- |
| loopback (`dev/compose.yaml`) | mounted as a volume: `./../web/tools/keycloak-theme/graal` → `/opt/keycloak/themes/graal`; `start-dev` hot-reloads it                   |
| `deploy/keycloak` (dev/prod)  | ConfigMap `graal-keycloak-theme-graal` (`templates/theme-configmap.yaml`, woff2 in `binaryData`), copy maintained by `sync-to-chart.sh` |

Who uses it: the `admin` realm (`dev/keycloak/admin-realm.json`, `loginTheme`), and each tenant
realm created by `graal-api` when `GRAAL_KEYCLOAK_LOGIN_THEME=graal` (workstream 11: the value was
`clarity`, a legacy theme that no longer exists).

Verify: `dev/keycloak/theme-check.sh` (renders the `admin` realm's login page with Playwright,
captures it into `docs/porting/captures/keycloak-login-graal.png`, and fails if `graal.css` is not served).
