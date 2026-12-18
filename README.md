# Lacydon

<p align="center">
  <strong>De la source au modèle en production, sur votre infrastructure.</strong><br>
  Le cœur open source de graal Data Platform : une plateforme data &amp; IA souveraine,<br>
  auto-hébergeable sur tout Kubernetes, pilotée par vos équipes <em>et</em> par vos agents IA.
</p>

<p align="center">
  <a href="https://github.com/graalsystems/lacydon/releases/latest"><img src="https://img.shields.io/github/v/release/graalsystems/lacydon?style=flat-square&label=release&color=2563eb" alt="Dernière release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/licence-Apache%202.0-16a34a?style=flat-square" alt="Apache 2.0"></a>
  <a href="https://graal.systems/docs/data-platform"><img src="https://img.shields.io/badge/docs-graal.systems-111827?style=flat-square&logo=readthedocs&logoColor=white" alt="Documentation"></a>
  <img src="https://img.shields.io/badge/Kubernetes-%E2%89%A5%201.29-326ce5?style=flat-square&logo=kubernetes&logoColor=white" alt="Kubernetes 1.29 et plus">
  <img src="https://img.shields.io/badge/OpenShift-pr%C3%AAt-ee0000?style=flat-square&logo=redhatopenshift&logoColor=white" alt="OpenShift">
  <img src="https://img.shields.io/badge/hors%20ligne-air--gapped-475569?style=flat-square" alt="Installation hors ligne">
  <br>
  <img src="https://img.shields.io/badge/Apache%20Iceberg-lakehouse-2b6cb0?style=flat-square&logo=apache&logoColor=white" alt="Apache Iceberg">
  <img src="https://img.shields.io/badge/Trino-SQL-dd00a1?style=flat-square&logo=trino&logoColor=white" alt="Trino">
  <img src="https://img.shields.io/badge/Spark-distribu%C3%A9-e25a1c?style=flat-square&logo=apachespark&logoColor=white" alt="Spark">
  <img src="https://img.shields.io/badge/MLflow-compatible-0194e2?style=flat-square&logo=mlflow&logoColor=white" alt="MLflow">
  <img src="https://img.shields.io/badge/agents%20IA-MCP-7c3aed?style=flat-square" alt="MCP">
  <img src="https://img.shields.io/badge/Java%2025-Spring%20Boot%204-6db33f?style=flat-square&logo=springboot&logoColor=white" alt="Java 25, Spring Boot 4">
</p>

<p align="center">
  <a href="#-démarrer-en-local"><b>Démarrer</b></a> ·
  <a href="https://graal.systems/docs/data-platform"><b>Documentation</b></a> ·
  <a href="INSTALL.md"><b>Installer sur Kubernetes</b></a> ·
  <a href="docs/site/fr/mcp.md"><b>Agents IA (MCP)</b></a> ·
  <a href="docs/adr/"><b>ADR</b></a> ·
  <a href="CONTRIBUTING.md"><b>Contribuer</b></a>
</p>

---

**Lacydon s'installe sur votre Kubernetes et vous emmène de l'exploration à la production, sans
faire sortir vos données de votre infrastructure.** Connecteurs, pipelines low-code qui s'exportent
en code, jobs et workflows, lakehouse Iceberg et SQL, notebooks, machine learning : tout le cycle
data & IA dans une seule plateforme. Vos équipes la pilotent depuis la console ; vos agents IA par le
protocole ouvert MCP, avec les mêmes droits, et chacune de leurs actions est attribuée.

> Open source (Apache 2.0) · auto-hébergeable · aucune CRD ni droit d'administration du cluster · formats ouverts, code exporté, réversible.

## ✨ Ce que fait la plateforme

<table>
<tr>
<td width="50%" valign="top">

### 🔌 Connecteurs
PostgreSQL, Oracle, SQL Server, MySQL, fichiers CSV et Parquet sur S3, SFTP, API REST, pont Hadoop
et HDFS, données SAS. Les identifiants sont des **secrets de projet**, jamais des champs du pipeline.

</td>
<td width="50%" valign="top">

### 🧩 Pipelines low-code → code
Un pipeline se dessine en glisser-déposer et s'**exporte en Pandas ou PySpark** : le code se relit, se
versionne et tourne sans la plateforme. Aperçu par étape et contrôles qualité.

</td>
</tr>
<tr>
<td valign="top">

### ⏱️ Jobs et workflows
Python, Spark, SQL, bash, notebooks, programmes SAS, dbt… Workflows en graphe, cron, déclencheurs
sur événement, backfills, reprises automatiques, logs en direct.

</td>
<td valign="top">

### 🗄️ Lakehouse et SQL
Tables **Apache Iceberg** sur votre S3, SQL fédéré avec **Trino**, catalogue en couches (bases, tables,
champs), éditeur SQL dans la console.

</td>
</tr>
<tr>
<td valign="top">

### 📓 Notebooks et espaces de travail
Jupyter, VS Code et RStudio dans le navigateur, derrière votre SSO.

</td>
<td valign="top">

### 🧠 Machine learning
Expériences et registre de modèles **compatibles avec le client MLflow**, serving de modèles, calcul
distribué et GPU.

</td>
</tr>
<tr>
<td valign="top">

### 🤖 Pilotée par vos agents IA
Un **serveur MCP** : des outils de lecture et d'écriture sous le compte de l'agent, aucun outil de
suppression activé par défaut, chaque action attribuée et notifiée.

</td>
<td valign="top">

### 🛡️ Gouvernance
Rôles et droits par projet, groupes, SSO (OIDC, Kerberos), audit, coûts par projet, une
NetworkPolicy par exécution.

</td>
</tr>
</table>

Le détail, famille par famille : [vue d'ensemble des capacités](docs/site/fr/scope.md).

## 🚀 Démarrer en local

Docker suffit (moteur avec compose v2), plus `bash` ≥ 4, `curl`, `jq` et `openssl` — ni JDK, ni
Node, ni Kubernetes :

```bash
git clone https://github.com/graalsystems/lacydon.git
cd lacydon
dev/up.sh
```

Au premier passage, l'API, la console et le moteur low-code sont compilés dans leurs images (quelques
minutes, le temps de télécharger les dépendances) ; les suivants démarrent en deux minutes environ.
Puis :

| | |
| :-- | :-- |
| **Console** | http://localhost:8090 — bouton « Platform administrator », utilisateur `platform-admin` |
| **Mot de passe** | `grep PLATFORM_ADMIN_PASSWORD dev/.env` (généré au premier passage, `dev/.env` est gitignoré) |
| **API** | http://localhost:8080/api/v1 |
| **Courriels envoyés** | http://localhost:8025 (Mailpit) |
| **Arrêter · repartir de zéro** | `dev/up.sh --down` · `dev/up.sh --reset` |

Un port déjà pris se déplace dans `dev/.env` (modèle : `dev/.env.example`), de même que l'autorité
d'un proxy d'entreprise qui intercepte TLS (`GRAAL_BUILD_CA_FILE`). Cette pile n'a pas de Kubernetes :
lancer des runs, des espaces de travail ou des entrepôts gérés demande la boucle k3d
([`dev/k3d/`](dev/k3d/)) ; construire et tester chaque partie : [`CONTRIBUTING.md`](CONTRIBUTING.md).

**Ensuite :** le [démarrage rapide](docs/site/fr/quickstart.md) fait tourner un premier job, et les
[cas d'usage](docs/site/fr/use-cases.md) construisent pas à pas un pipeline planifié, un projet dbt,
un agent IA branché par MCP…

## ☸️ Installer sur Kubernetes

[`INSTALL.md`](INSTALL.md) installe la plateforme sur **n'importe quel cluster conforme** avec les
charts Helm de [`deploy/`](deploy/) et leur profil *vanilla* : aucune CRD, aucun objet de niveau
cluster, aucun droit d'administration pour `graal-api`, tous les pods en Pod Security **restricted**.
Le même guide couvre **OpenShift** (SCC `restricted-v2`) et l'installation **hors ligne**
(`deploy/airgap/` : charts, images et manifeste de digests). La ligne de commande `graalctl` et le
fournisseur Terraform `graalsystems` décrivent la plateforme en code
([CLI et Terraform](docs/site/fr/cli-and-terraform.md)).

## 🏗️ Architecture

```mermaid
flowchart TB
    U["👩‍💻 Équipes<br/>console · graalctl · Terraform"] --> API
    AG["🤖 Agents IA<br/>serveur MCP"] --> API
    API["graal-api<br/>monolithe modulaire Spring Boot<br/>API REST · ordonnanceur Kubernetes"]
    API --> LC["lowcode<br/>DAG → Pandas / PySpark"]
    API --> PG[("PostgreSQL")]
    API --> KC["Keycloak<br/>SSO · OIDC · Kerberos"]
    API -- "un pod par run,<br/>une NetworkPolicy par run" --> RUN["namespace graal-run<br/>Spark · Python · SQL · notebooks · serving"]
    RUN --> S3[("S3<br/>tables Iceberg")]
    RUN --> SRC["Vos sources<br/>bases · fichiers · API · Hadoop · SAS"]
```

| Dossier | Contenu |
| :-- | :-- |
| [`backend/`](backend/) | Monolithe modulaire Spring Boot (API REST, ordonnanceur Kubernetes) |
| [`lowcode/`](lowcode/) | Service DAG → code (Pandas, PySpark…) |
| [`runtime-images/`](runtime-images/) | Images des workloads : Spark, Flink, Beam, Ray, Dask, Trino, Airflow, dbt, Jupyter, RStudio, MLflow, Superset… |
| [`web/`](web/) | Console React, serveur MCP, CLI, tokens de design (le site graal.systems vit dans `graalsystems/website`) |
| [`deploy/`](deploy/) | Charts Helm : `graal` (parapluie), `keycloak`, `postgres`, `graal-runtime` (droits de `graal-api` sur `graal-run`) |
| [`dev/`](dev/) | Boucle de développement locale (compose, k3d, seed, smoke) |
| [`docs/`](docs/) | ADR, guides, runbooks, et la source de la documentation publique (`docs/site/`, FR et EN) |

## 🏷️ Le nom

« graal » reste la marque de l'éditeur (GRAAL.SYSTEMS SAS) et le nom du produit commercial ; Lacydon
nomme le cœur libre, son dépôt et sa documentation. Le nom vient de la calanque où les Phocéens
fondent Massalia, aujourd'hui le Vieux-Port de Marseille.

> **Ce que le nom ne change pas** : la CLI (`graalctl`), les paquets Java (`graal.systems.*`), les
> variables (`GRAAL_*`), les images (`graal-*`) et les domaines (`*.graal.systems`) gardent leur nom
> (`noms-communautaires.md` §1). Lacydon se pilote avec `graalctl`.

Produit compagnon, indépendant et complémentaire : graal Agentic Platform,
[`graalsystems/tranibor`](https://github.com/graalsystems/tranibor), qui peut confier ses calculs
longs à Lacydon par son serveur MCP.

## 📚 Documentation

La documentation publique est publiée sur
**[graal.systems/docs/data-platform](https://graal.systems/docs/data-platform)**
([en anglais](https://graal.systems/en/docs/data-platform)) ; sa source est
[`docs/site/`](docs/site/).

| Pour commencer | Pour aller plus loin |
| :-- | :-- |
| [Concepts et vocabulaire](docs/site/fr/concepts.md) | [Architecture](docs/site/fr/architecture.md) · [Souveraineté](docs/site/fr/sovereignty.md) |
| [Démarrage rapide](docs/site/fr/quickstart.md) | [Sécurité et gouvernance](docs/site/fr/security.md) · [Rôles et permissions](docs/site/fr/roles-and-permissions.md) |
| [Jobs et workflows](docs/site/fr/jobs-and-workflows.md) | [API REST](docs/site/fr/api.md) · [Agents IA (MCP)](docs/site/fr/mcp.md) |
| [Données et SQL](docs/site/fr/data-and-sql.md) | [Dépannage](docs/site/fr/troubleshooting.md) · [ADR](docs/adr/) |

## 🤝 Licence, contributions, sécurité

Lacydon est publié sous licence Apache 2.0 ([`LICENSE`](LICENSE), [`NOTICE`](NOTICE)). Les
contributions sont les bienvenues : [`CONTRIBUTING.md`](CONTRIBUTING.md) (commits signés *Developer
Certificate of Origin*, pas de CLA ; issues et PR en français ou en anglais). Signaler une
vulnérabilité : [`SECURITY.md`](SECURITY.md), jamais dans une issue publique.

Questions, bogues et demandes de fonctionnalité : les
[issues](https://github.com/graalsystems/lacydon/issues/new/choose). Chacun suit le
[code de conduite](CODE_OF_CONDUCT.md).
