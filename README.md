# Lacydon

**Lacydon, le cœur open source (Apache 2.0) de graal Data Platform.** « graal » reste la marque de l'éditeur (GRAAL.SYSTEMS SAS) et le nom du produit commercial ; Lacydon nomme le cœur libre, son dépôt et sa documentation. Le nom vient de la calanque où les Phocéens fondent Massalia, aujourd'hui le Vieux-Port de Marseille.

> **Ce que le nom ne change pas** : la CLI (`graalctl`), les paquets Java (`graal.systems.*`), les variables (`GRAAL_*`), les images (`graal-*`) et les domaines (`*.graal.systems`) gardent leur nom (`noms-communautaires.md` §1). Lacydon se pilote avec `graalctl`.

Plateforme data & IA **souveraine**, auto-hébergeable sur tout Kubernetes, pilotable par vos équipes **et par vos agents IA** (MCP).

> Dépôt : `graalsystems/lacydon`. Compagnon : graal Agentic Platform, `graalsystems/tranibor`.

| Dossier | Contenu |
|---|---|
| `backend/` | Monolithe modulaire Spring Boot (API REST, scheduler Kubernetes) |
| `lowcode/` | Service DAG → code (Pandas, PySpark…) |
| `runtime-images/` | Images des workloads utilisateurs |
| `web/` | Console React, serveur MCP, CLI, tokens de design (le site graal.systems vit dans `graalsystems/graal-systems-website`) |
| `deploy/` | Charts Helm : `graal` (parapluie), `keycloak`, `postgres`, `graal-runtime` (droits de `graal-api` sur `graal-run`) |
| `dev/` | Boucle de développement locale (compose, k3d, seed, smoke) |
| `docs/` | ADR, guides, runbooks |

## Démarrer en local

Docker suffit (moteur avec compose v2), plus `bash` ≥ 4, `curl`, `jq` et `openssl` — ni JDK, ni Node, ni Kubernetes :

```bash
dev/up.sh
```

Au premier passage, l'API, la console et le moteur low-code sont compilés dans leurs images (quelques
minutes, le temps de télécharger les dépendances) ; les suivants démarrent en deux minutes environ.
Puis :

| | |
|---|---|
| Console | http://localhost:8090 — bouton « Platform administrator », utilisateur `platform-admin` |
| Mot de passe | `grep PLATFORM_ADMIN_PASSWORD dev/.env` (généré au premier passage, `dev/.env` est gitignoré) |
| API | http://localhost:8080/api/v1 |
| Courriels envoyés | http://localhost:8025 (Mailpit) |
| Arrêter · repartir de zéro | `dev/up.sh --down` · `dev/up.sh --reset` |

Un port déjà pris se déplace dans `dev/.env` (modèle : `dev/.env.example`), de même que
l'autorité d'un proxy d'entreprise qui intercepte TLS (`GRAAL_BUILD_CA_FILE`). Cette pile n'a pas de
Kubernetes : lancer des runs, des espaces de travail ou des entrepôts gérés demande la boucle k3d,
et modifier le code avec rechargement demande la boucle de développement — les deux sont décrites
dans `dev/CLAUDE.md`. L'installation sur un Kubernetes : [`INSTALL.md`](INSTALL.md).

## Licence, contributions, sécurité

Lacydon est publié sous licence Apache 2.0 ([`LICENSE`](LICENSE), [`NOTICE`](NOTICE)). Contribuer :
[`CONTRIBUTING.md`](CONTRIBUTING.md) (commits signés *Developer Certificate of Origin*, pas de CLA).
Signaler une vulnérabilité : [`SECURITY.md`](SECURITY.md), jamais dans une issue publique.
