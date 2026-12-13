# `web/tools/keycloak-theme` — le thème de connexion `graal`

Un thème Keycloak **de couleurs seulement** : il étend `keycloak.v2` (PatternFly 5, Keycloak 26) et
ne redéfinit ni gabarit `.ftl` ni classe `kc*`. Direction **« nuit électrique »** (2026-10-02), sombre, la même
que la page de connexion de la console : aurore granuleuse, angles droits, carte à ombre décalée, bouton
principal en dégradé indigo en Geist Mono.

Le thème est **généré** par `graal-outputs keycloak` (`@graalsystems/outputs`, devDependency de `web/package.json`) :
`node web/tools/keycloak-theme/gen.mjs` le réécrit à partir du thème `graal-night` (`graal.css`, dont le bloc
`<graal-tokens>`, `theme.properties`, les deux logos, Geist et Geist Mono en woff2 latins OFL-1.1) et y
recopie les messages `graal/login/messages` (`fr`, `en`), seul fichier à éditer à la main. `gen.mjs --check`
n'écrit rien et échoue si `graal/` diverge ; `sync-to-chart.sh --check`, donc `deploy/check-charts.sh`, l'appelle.
Le binaire est celui de `web/node_modules/.bin` (`pnpm -C web install` d'abord) ; `GRAAL_OUTPUTS_BIN` en désigne
un autre. Les commentaires de `graal.css` et de `theme.properties` sont ceux du gabarit du paquet (en anglais) :
ne pas les retoucher ici. Geist et Geist Mono sont **livrées** dans `login/resources/fonts/` : aucune police ni
script distant (souveraineté : rien ne sort du poste pendant la connexion).

Après toute modification : `node web/tools/keycloak-theme/gen.mjs && web/tools/keycloak-theme/sync-to-chart.sh`
(ce dernier recopie le thème dans le chart et met à jour l'empreinte `graal.systems/theme-sha` de
`deploy/keycloak/values.yaml`).

| Où                                 | Comment le thème arrive                                                                                                              |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| boucle locale (`dev/compose.yaml`) | monté en volume : `./../web/tools/keycloak-theme/graal` → `/opt/keycloak/themes/graal` ; `start-dev` le recharge à chaud             |
| `deploy/keycloak` (dev/prod)       | ConfigMap `graal-keycloak-theme-graal` (`templates/theme-configmap.yaml`, woff2 en `binaryData`), copie tenue par `sync-to-chart.sh` |

Qui l'utilise : le realm `admin` (`dev/keycloak/admin-realm.json`, `loginTheme`), et chaque realm
tenant créé par `graal-api` quand `GRAAL_KEYCLOAK_LOGIN_THEME=graal` (chantier 11 : la valeur était
`clarity`, un thème du legacy qui n'existe plus).

Vérifier : `dev/keycloak/theme-check.sh` (rend la page de connexion du realm `admin` avec Playwright,
capture dans `docs/porting/captures/keycloak-login-graal.png`, et échoue si `graal.css` n'est pas servi).
