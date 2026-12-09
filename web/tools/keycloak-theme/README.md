# `web/tools/keycloak-theme` — le thème de connexion `graal`

Un thème Keycloak **de couleurs seulement** : il étend `keycloak.v2` (PatternFly 5, Keycloak 26) et
ne redéfinit ni gabarit `.ftl` ni classe `kc*`. Direction **« nuit électrique »** (2026-10-02), sombre, la même
que la page de connexion de la console : aurore granuleuse, angles droits, carte à ombre décalée, bouton
principal en dégradé indigo en Geist Mono. Les couleurs sont **générées** depuis `web/packages/tokens`
(`node web/tools/keycloak-theme/gen-colors.mjs` réécrit le bloc `<graal-tokens>` de `graal.css` ;
`sync-to-chart.sh --check`, donc `deploy/check-charts.sh`, échoue s'il diverge). Le logo affiché,
`graal-logo-graphite.svg` (wordmark clair, anneaux du sigle en lime), est **généré** par le même
script depuis `packages/tokens/src/logo-paths.ts`. Geist et Geist Mono (woff2 latins, OFL-1.1) sont **livrées**
dans `login/resources/fonts/` : aucune police ni script distant (souveraineté : rien ne sort du
poste pendant la connexion). Remonter les polices : recopier les deux `*-latin-wght-normal.woff2`
depuis `web/packages/tokens/node_modules/@fontsource-variable/{geist,geist-mono}/files/`.

| Où                                 | Comment le thème arrive                                                                                                              |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| boucle locale (`dev/compose.yaml`) | monté en volume : `./../web/tools/keycloak-theme/graal` → `/opt/keycloak/themes/graal` ; `start-dev` le recharge à chaud             |
| `deploy/keycloak` (dev/prod)       | ConfigMap `graal-keycloak-theme-graal` (`templates/theme-configmap.yaml`, woff2 en `binaryData`), copie tenue par `sync-to-chart.sh` |

Qui l'utilise : le realm `admin` (`dev/keycloak/admin-realm.json`, `loginTheme`), et chaque realm
tenant créé par `graal-api` quand `GRAAL_KEYCLOAK_LOGIN_THEME=graal` (chantier 11 : la valeur était
`clarity`, un thème du legacy qui n'existe plus).

Vérifier : `dev/keycloak/theme-check.sh` (rend la page de connexion du realm `admin` avec Playwright,
capture dans `docs/porting/captures/keycloak-login-graal.png`, et échoue si `graal.css` n'est pas servi).
