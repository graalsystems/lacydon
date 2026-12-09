# `deploy/airgap/` — installer graal sans accès sortant (registre F9.4, 2026-10-10)

Deux scripts, deux postes :

| Étape | Où | Commande | Ce qu'elle produit |
|---|---|---|---|
| 1. Bundle | un poste qui atteint le registre source (Harbor de l'éditeur) **ou** qui a les images dans son démon docker | `deploy/airgap/bundle.sh --sortie <rép> --valeurs-graal <f>… --valeurs-keycloak <f>… [--set-graal k=v]… [--image <réf>]… [--depuis-docker <table>]` | `charts/` (les trois charts, `helm package`), `images/` (une disposition OCI par image tirée — **digest conservé** — ou une archive `docker save`), `manifest.tsv`, `SHA256SUMS`, `values/`, `rendu.yaml` |
| 2a. Pousser | un poste du site qui atteint VOTRE registre | `deploy/airgap/install.sh --bundle <rép> --etape pousser --registre <préfixe vu des nœuds> [--registre-push <adresse vue du poste>] [--insecure]` | `SHA256SUMS` vérifié ; images poussées (`crane push`) ; `generated/graal-airgap.yaml` et `generated/keycloak-airgap.yaml` |
| 2b. Installer | un poste qui atteint l'API Kubernetes | `deploy/airgap/install.sh --bundle <rép> --etape helm -n graal --valeurs-graal <f>… --valeurs-keycloak <f>…` | `graal-keycloak` puis `graal`, depuis `charts/`, vos valeurs puis les surcouches générées |

`--etape tout` enchaîne 2a et 2b quand un seul poste atteint les deux. Outils : `helm` ≥ 3.14 et `crane`
(go-containerregistry, Apache-2.0), plus `docker` pour `--depuis-docker`. Aucun dépôt de charts : le
sous-chart keycloakx est vendoré.

## Ce que le bundle contient, et pourquoi c'est la bonne liste

Les images ne sont pas listées à la main : `bundle.sh` **rend** les charts avec VOS valeurs et lit
chaque `image:` des conteneurs et init-containers, puis chaque `GRAAL_RUNTIME_IMAGE_*` du ConfigMap de
graal-api — les images que graal-api passera aux jobs des utilisateurs. Une image de runtime absente
du bundle donnerait un job en `ImagePullBackOff` sur le site ; une valeur vide (`api.runtimeImages.<type>:
""`) coupe le type (501) au lieu de le laisser échouer. `--runtime python,toolbox` restreint la liste,
`--sans-runtime` la retire, `--image` ajoute ce que le chart ne rend pas (votre PostgreSQL, les images
système de votre distribution Kubernetes).

`manifest.tsv` : une ligne par image — la référence cible (sans digest), le fichier, le type
(`oci` / `docker`), le digest attendu (celui des valeurs, s'il y en a un), le digest du bundle, et les
types de job qu'elle sert.

## Le registre : `global.imageRegistry`

`global.imageRegistry` est OBLIGATOIRE (DP-1, 2026-11-12) : les références du chart lui sont
RELATIVES (`graal/graal-api`, `graal-runtime/python`…), et `graal.registry` (`_helpers.tpl`) les en
préfixe — images rendues **et** images de runtime. Au bundle, posez le registre SOURCE (celui que
l'éditeur vous indique) : `--set-graal global.imageRegistry=<registre source>` et, côté keycloak,
`keycloakx.image.repository` complet. `install.sh --etape pousser` écrit ensuite
`global.imageRegistry: <préfixe>` (VOTRE registre) ; le chemin reste le même. Il écrit aussi, par composant, le tag et le **digest relus dans votre
registre** (`crane digest`) : un digest de Harbor ne vaut plus rien quand l'image a été réempaquetée
(`docker save` recompose le manifeste), et le chart tire par digest (ADR 0030). Avec une disposition OCI
(`crane pull --format=oci`), le digest est conservé — mais seulement pour la plateforme tirée
(linux/amd64) : un digest d'INDEX multi-plateformes ne se retrouve pas, d'où la relecture
systématique. L'image de Keycloak (sous-chart) se règle par `keycloakx.image.repository`, que la
surcouche keycloak pose.

## Prouvé

`dev/airgap/preuve.sh` (sous `dev/verrou.sh pile-a 60m`) le joue sur un nœud k3s dont l'UNIQUE réseau
docker est `--internal` (aucune sortie), registre local sur ce réseau, `--system-default-registry`
pour que même la pause et CoreDNS viennent du registre. Résultat et limites :
`dev/k3d/platform/README.md`, « Installation hors ligne ».

## Ce qui n'est pas couvert

| # | Point | Pourquoi |
|---|---|---|
| 1 | Signature cosign des images sur le site | `crane push` recopie les couches, pas les signatures (artefacts `sha256-….sig`) : à recopier par `cosign copy` si la vérification de signature est exigée chez vous |
| 2 | Images système de VOTRE distribution | la preuve embarque celles de k3s (pause, CoreDNS) par `--image` ; une autre distribution a les siennes |
| 3 | `deploy/postgres` (Zalando) | empaqueté, mais son opérateur et l'image Spilo sont hors bundle : le profil vanilla prend une base fournie |
| 4 | Registre avec authentification | `crane auth login` sur le poste qui pousse, et un `imagePullSecrets` dans vos valeurs (`kubectl create secret docker-registry`) |
