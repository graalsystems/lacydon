# backend/ENV.md — variables d'environnement du backend (S0)

Toutes les valeurs sensibles du legacy ont été remplacées par des placeholders `${VAR}`
(voir `../docs/securite/backend-secrets-trouves.md`).
Ce fichier est le **contrat** entre le code et Infisical.

- Projet Infisical : `graal` — environnements `dev` / `prod` — dossier **`/app`**
  (convention et nommage : ceux du coffre de l'exploitant).
- La clé Infisical **porte le même nom** que la variable d'environnement : pas de préfixe
  d'environnement, pas de re-préfixe par le dossier.
- Aucune valeur par défaut n'est fournie dans le code : une variable absente ⇒ le contexte Spring
  refuse de démarrer (c'est voulu, on ne veut pas de repli silencieux sur un identifiant en dur).

> **Deux dictionnaires, et un pont entre les deux.** Ce fichier est le contrat **Infisical** : le
> nom des clés **dans le coffre**, et d'où vient chaque valeur. Ce n'est **pas** la liste des noms
> que l'application lit — ceux-là sont préfixés `GRAAL_` et vivent dans
> `app/src/main/resources/{application,graal-defaults}.yml` (`feign-loopback.yml` a disparu au C6). **C'est le chart qui
> fait le pont** entre les deux ([ADR 0013](../docs/adr/0013-le-chart-s-aligne-sur-l-application.md)).
> La §2 les liste, pour que le pont puisse être écrit et relu ; elle ne remplace pas la §1.
>
> Les colonnes « Utilisée par » des sections 1 et 3 citent des `platform-<service>.yml` que le
> monolithe **ne charge plus**. Elles restent parce qu'elles disent d'où vient chaque secret et
> lesquels sont à révoquer. Les modules `*/server` et `system/jobs/kubernetes-tasks` qui les
> portaient ont été supprimés au chantier C3 (2026-09-27) : les relire avec
> `git show 69f4023:backend/<chemin>`.

## 1. Secrets (Infisical `graal` → `/app`) — **le contrat du coffre**

| Variable | Utilisée par | Sens | Clé Infisical `/app` |
|---|---|---|---|
| `KEYCLOAK_ADMIN_USERNAME` | `*/server/.../shared-auth.yml` (firewall, iam, system, tenant), `system/jobs/kubernetes-tasks/.../shared-auth.yml` | Compte `admin-cli` du realm `master` (provisioning des realms tenants) | `KEYCLOAK_ADMIN_USERNAME` |
| `KEYCLOAK_ADMIN_PASSWORD` | idem | Mot de passe du compte ci-dessus | `KEYCLOAK_ADMIN_PASSWORD` |
| `KEYCLOAK_BILLING_API_CLIENT_SECRET` | `billing/server/.../shared-api.yml` | Secret du client OIDC confidentiel du service billing | `KEYCLOAK_BILLING_API_CLIENT_SECRET` |
| `KEYCLOAK_CODE_API_CLIENT_SECRET` | `code/server/.../shared-api.yml` | idem, service code | `KEYCLOAK_CODE_API_CLIENT_SECRET` |
| `KEYCLOAK_FIREWALL_API_CLIENT_SECRET` | `firewall/server/.../shared-api.yml` | idem, service firewall | `KEYCLOAK_FIREWALL_API_CLIENT_SECRET` |
| `KEYCLOAK_IAM_API_CLIENT_SECRET` | `iam/server/.../shared-api.yml` | idem, service iam | `KEYCLOAK_IAM_API_CLIENT_SECRET` |
| `KEYCLOAK_META_API_CLIENT_SECRET` | `meta/server/.../shared-api.yml` | idem, service meta | `KEYCLOAK_META_API_CLIENT_SECRET` |
| `KEYCLOAK_NOTIFICATION_API_CLIENT_SECRET` | `notification/server/.../shared-api.yml` | idem, service notification | `KEYCLOAK_NOTIFICATION_API_CLIENT_SECRET` |
| `KEYCLOAK_SUPPORT_API_CLIENT_SECRET` | `support/server/.../shared-api.yml` | idem, service support | `KEYCLOAK_SUPPORT_API_CLIENT_SECRET` |
| `KEYCLOAK_SYSTEM_API_CLIENT_SECRET` | `system/server/.../shared-api.yml` ; `wrapper-mlflow/.../shared-api.yml` jusqu'au C6 (supprimé en e7e8cc32 : le wrapper appelle `system` en mémoire, plus par un client Feign authentifié) | idem, service system | `KEYCLOAK_SYSTEM_API_CLIENT_SECRET` |
| `KEYCLOAK_KUBERNETES_TASKS_CLIENT_SECRET` | `system/jobs/kubernetes-tasks/.../kubernetes-tasks.yml` | Client OIDC du job k8s de maintenance | `KEYCLOAK_KUBERNETES_TASKS_CLIENT_SECRET` |
| `KEYCLOAK_FEDERATED_CLIENT_ID` | `tenant/server/.../shared-auth.yml` | Client OIDC de fédération d'identité (SSO client) | `KEYCLOAK_FEDERATED_CLIENT_ID` |
| `KEYCLOAK_FEDERATED_CLIENT_SECRET` | idem | Secret du client de fédération | `KEYCLOAK_FEDERATED_CLIENT_SECRET` |
| `WORKSPACE_SESSION_KEY` | `graal-defaults.yml` (`platform.workspace.proxy-cookie-secret`) → `WorkspaceKeys` (relais `WorkspaceProxyFilter`, gabarit `workspace.deployment.yaml.ftl`) | Clé des espaces de travail (ADR 0028) : ticket et cookie signés, identifiant dérivé de l'outil. ≥ 16 octets, 32 recommandés (`openssl rand -base64 32`) ; absente : 501. Remplace `KEYCLOAK_PROXY_COOKIE_SECRET` (oauth2-proxy, retiré) | `WORKSPACE_SESSION_KEY` |
| `S3_ADMIN_ACCESS_KEY_ID` | `system/server/.../shared-auth.yml`, `tenant/server/.../shared-auth.yml` | Compte S3/MinIO d'administration (création des buckets par tenant) | `S3_ADMIN_ACCESS_KEY_ID` |
| `S3_ADMIN_SECRET_ACCESS_KEY` | idem | Secret du compte ci-dessus | `S3_ADMIN_SECRET_ACCESS_KEY` |
| `S3_ACCESS_KEY_ID` | seeds Liquibase `tenant/extensions/jdbc-tenant-registry/.../init-data-tenant.csv`, `system/extensions/jdbc-job-storage/.../updates-0.2-data-infrastructure.csv`, `.../db.changelog-job-updates-1.0.xml` | Compte S3 des buckets de données de démo (libraries, projects, eventlogs) | `S3_ACCESS_KEY_ID` |
| `S3_SECRET_ACCESS_KEY` | idem | Secret du compte ci-dessus | `S3_SECRET_ACCESS_KEY` |
| `GRAAL_SEED_USER_PASSWORD` | `iam/extensions/jdbc-iam-storage/.../init-data-user.csv` (contextes `local`, `dev`, `beta`, `staging`) | Mot de passe unique des comptes de démonstration insérés par Liquibase | `GRAAL_SEED_USER_PASSWORD` |
| `SMTP_USERNAME` | `notification/server/.../platform-notification.yml`, `tenant/server/.../platform-tenant.yml`, `tenant/server/.../shared-auth.yml` | Compte SMTP sortant (Mailjet dans le legacy) | `SMTP_USERNAME` |
| `SMTP_PASSWORD` | idem | Mot de passe SMTP | `SMTP_PASSWORD` |
| `TEAMS_WEBHOOK_URL` | `notification/server/.../platform-notification.yml` | URL de webhook Teams (le secret est dans le chemin de l'URL) | `TEAMS_WEBHOOK_URL` |
| `ALTCHA_HMAC_KEY` | `graal.support.altcha.hmac-key` ← `GRAAL_ALTCHA_HMAC_KEY` (`ChallengeManager`, SEC-8, 2026-10-06) | Clé HMAC qui signe les défis ALTCHA des tickets ouverts sans compte (formulaire de contact du site). **Remplace la paire `RECAPTCHA_API_KEY` / `RECAPTCHA_SITE_KEY`** (Google reCAPTCHA retiré : plus aucun service tiers). ≥ 32 caractères (`openssl rand -hex 32`), sinon refus de démarrer ; rotatable (seuls les défis en cours, 10 min, deviennent invalides). Dans `api.requiredSecretKeys` du chart | `ALTCHA_HMAC_KEY` |
| `STRIPE_SECRET_KEY` | `graal.billing.stripe.secret-key` ← `GRAAL_STRIPE_SECRET_KEY` (`StripeConfigured`, L01, 2026-10-10, ADR 0036) | Clé secrète Stripe (`sk_live_…`). **FACULTATIVE** : absente (ou `<no value>`), le fournisseur de paiement est le fournisseur manuel (mandat SEPA déclaré, virement) et rien ne parle à Stripe. `optional: true` dans `api.secretEnv` | `STRIPE_SECRET_KEY` |
| `STRIPE_WEBHOOK_SECRET` | `graal.billing.stripe.webhook-secret` ← `GRAAL_STRIPE_WEBHOOK_SECRET` | Secret de signature des webhooks Stripe (`whsec_…`) : sans lui, tout `POST /stripe/webhook` est refusé (400) quand Stripe est configuré. Facultatif comme la clé | `STRIPE_WEBHOOK_SECRET` |
| `SIGNUP_INVITATION_SECRET` | `graal.support.signup.invitation-secret` ← `GRAAL_SIGNUP_INVITATION_SECRET` (`SignupGate`, D9, 2026-11-15) | Clé HMAC qui signe les liens d'invitation à l'inscription (`POST /signup-invitations`, réservé à l'administrateur de plateforme). Sans elle : inscription FERMÉE (aucune invitation valide) et émission 501. ≥ 32 caractères (`openssl rand -hex 32`), sinon refus de démarrer ; rotatable (les invitations en cours deviennent invalides). Facultatif au démarrage (`optional`) | `SIGNUP_INVITATION_SECRET` |
| `BILLING_SIGNING_KEYSTORE` | `graal.billing.signing.keystore` ← `GRAAL_BILLING_SIGNING_KEYSTORE` (`InvoiceSigningKeys`, L01 vague 2, ADR 0038) | La clé qui signe les factures PDF (PAdES) : un PKCS#12 **en base64** — le certificat d'une autorité qualifiée si l'opérateur veut une signature qui vaut preuve d'identité. **FACULTATIVE** : absente, graal génère une clé RSA 3072 auto-signée au premier usage, la garde dans `s_billing.signing_key`, clé privée scellée (ADR 0015). `optional: true` dans `api.secretEnv` | `BILLING_SIGNING_KEYSTORE` |
| `BILLING_SIGNING_KEYSTORE_PASSWORD` | `graal.billing.signing.keystore-password` ← `GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD` | Le mot de passe du PKCS#12 ci-dessus. Facultatif comme lui | `BILLING_SIGNING_KEYSTORE_PASSWORD` |
| `VAULT_TOKEN` | `tenant/server/.../platform-tenant.yml` | Jeton du Vault legacy (métadonnées tenant). Voir « points ouverts » | `VAULT_TOKEN` |
| `LOKI_PASSWORD` | `tenant/server/.../platform-tenant.yml` (commenté), `system/extensions/jdbc-job-storage/.../local/updates-0.2-data-infrastructure.csv` | Mot de passe du push Loki des logs de run | `LOKI_PASSWORD` |
| `VICTORIAMETRICS_PASSWORD` | `tenant/server/.../platform-tenant.yml` | Mot de passe d'écriture VictoriaMetrics (métriques de run) | `VICTORIAMETRICS_PASSWORD` |
| `STARBURST_DOCKERCONFIG` | `system/server/.../platform-system.yml` (`starburst.docker-config-json`) | `dockerconfigjson` **déjà encodé en base64** pour `harbor.starburstdata.net` | `STARBURST_DOCKERCONFIG` |
| `STARBURST_REGISTRY_USERNAME` | `system/server/.../platform-system.yml` → `KubernetesDataWarehouseSchedulerAdapter` → `starburst.config.yaml.ftl` | Compte de pull du registre Starburst (values Helm du DWH) | `STARBURST_REGISTRY_USERNAME` |
| `STARBURST_REGISTRY_PASSWORD` | idem | Mot de passe du compte ci-dessus | `STARBURST_REGISTRY_PASSWORD` |
| `MLFLOW_S3_ACCESS_KEY_ID` | `deploy/graal/templates/mlflow.yaml` (pod **MLflow**, pas graal-api), posée en `AWS_ACCESS_KEY_ID` | Compte S3 (RGW) **dédié** au bucket des artefacts MLflow (`mlflow.artifacts.bucket`). Requise seulement quand `mlflow.enabled` ; gardée par le `preflight-secrets` du pod MLflow | `MLFLOW_S3_ACCESS_KEY_ID` |
| `MLFLOW_S3_SECRET_ACCESS_KEY` | idem, posée en `AWS_SECRET_ACCESS_KEY` | Secret du compte ci-dessus | `MLFLOW_S3_SECRET_ACCESS_KEY` |
| `HARBOR_PULL_DOCKERCONFIG` | `system/server/.../platform-system.yml` (`platform.docker-config-json`) | `dockerconfigjson` **en JSON brut** (pas base64) du compte de pull des images de runtime. Remplace le PAT Docker Hub du legacy | `HARBOR_PULL_DOCKERCONFIG` |
| `PLATFORM_ADMIN_PASSWORD` | chart `deploy/graal` (garde `preflight-secrets`) | Mot de passe du compte d'administration de la plateforme dans le realm `admin` (voir `dev/keycloak/README.md`) | `PLATFORM_ADMIN_PASSWORD` |
| `GRAAL_SEED_CLIENT_SECRET` | idem | Secret du client OIDC utilisé par le seed du realm `admin` | `GRAAL_SEED_CLIENT_SECRET` |
| `GRAAL_INTERNAL_CLIENT_SECRET` | idem | Secret du client OIDC des appels internes du realm `admin` | `GRAAL_INTERNAL_CLIENT_SECRET` |
| `GRAAL_SECRETS_SALT_KEY` | **S5 : lue** — `graal.secrets.salt-key`, `EncryptedMetadataTenantSecretStore` ([ADR 0015](../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)) | **Clé racine du coffre des locataires. OBLIGATOIRE et NON ROTATABLE** : absente, courte (< 16) ou égale à `<no value>`, `graal-api` refuse de démarrer en la nommant ; changée, tout ce qui a été scellé devient illisible. Au moins 32 caractères (`openssl rand -hex 16`). **À remettre dans `api.requiredSecretKeys` du chart** (dette 6) | `GRAAL_SECRETS_SALT_KEY` |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | **lue depuis le 2026-10-10** — `graal.secrets.previous-salt-keys` ([ADR 0039](../docs/adr/0039-la-racine-du-coffre-des-locataires-tourne-par-enveloppe.md)) | **Facultative.** Les racines PRÉCÉDENTES du coffre, séparées par des virgules, le temps d'une rotation : la nouvelle va dans `GRAAL_SECRETS_SALT_KEY`, l'ancienne ici ; quand `GET /secrets-rotation` rend `complete: true`, on la retire. Même garde que la racine (≥ 16 caractères, jamais la sentinelle `<no value>`). Depuis le format `enc:v2`, la racine **se change** : le « NON ROTATABLE » ne vaut plus que pour qui reste en `enc:v1` | — |
| `TRINO_JWT_KEY` | chart `deploy/graal` : Trino (fichier `/etc/trino-secrets/jwt.key`) **et** graal-api (`GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY`, `optional`) — ADR 0020 §3, 2026-09-30 | Clé HMAC (HS256) des jetons que graal-api présente au Trino de la plateforme. **Base64**, au moins 32 octets : `openssl rand -base64 48`. Rotatable (Trino et l'API redémarrent, aucune donnée scellée) | `TRINO_JWT_KEY` |
| `TRINO_SHARED_SECRET` | chart `deploy/graal` : Trino (`internal-communication.shared-secret`) | Secret des échanges internes coordinateur ↔ workers, exigé par Trino dès qu'une authentification est active. `openssl rand -base64 48` | `TRINO_SHARED_SECRET` |
| `ICEBERG_RUN_TOKEN_KEY` | chart `deploy/graal` : graal-api SEUL (`GRAAL_ICEBERG_RUN_TOKEN_KEY`, `optional`) — ADR 0029, 2026-10-02 | Clé HMAC-SHA256 des jetons de run de la façade REST Iceberg. **Au moins 32 octets** (`openssl rand -base64 48`) : plus courte, graal-api refuse de démarrer ; absente, aucun run n'obtient le catalogue. Rotatable : les runs en cours perdent la façade, rien n'est scellé | `ICEBERG_RUN_TOKEN_KEY` |
| `YARN_BRIDGE_TOKEN_KEY` | chart `deploy/graal` : graal-api (`GRAAL_YARN_TOKEN_KEY`, `optional`) ET le Deployment `yarn-bridge` (même nom, `optional`) — ADR 0054, 2026-10-10 | Clé HMAC-SHA256 des jetons du pont YARN (émis par `GET /bridges/{id}`, vérifiés par le pont et par `/yarn/v1`). **Au moins 32 octets** (`openssl rand -base64 48`) : plus courte, graal-api et le pont refusent de démarrer ; absente, aucun jeton n'est émis et le pont refuse chaque appel. Rotatable : les jetons déjà remis cessent de valoir | `YARN_BRIDGE_TOKEN_KEY` |
| `RUNTIME_PRIVATE_PULL_USERNAME` | chart `deploy/graal` : graal-api SEUL (`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`, `optional`) — 2026-10-24 | **Facultatif.** Robot Harbor en **lecture seule** sur le projet privé des images de runtime (`api.runtimePrivateImagePrefix`, par exemple `graal-runtime-gpu`, robot `graal-runtime-gpu-puller`), au format `robot$…`. Remis par run dans `<clé>-pull`, jamais posé à demeure dans `graal-run`. Absent alors que le préfixe est posé : un run sur une image privée répond 501 `runtime-image/private-pull` | Robot Harbor (coffre de l'exploitant) |
| `RUNTIME_PRIVATE_PULL_PASSWORD` | idem (`GRAAL_RUNTIME_PRIVATE_PULL_PASSWORD`) | Secret du robot ci-dessus. Rotatable : les runs suivants prennent la nouvelle valeur au redémarrage de graal-api | idem |
| `STARBURST_PULL_USERNAME` | chart `deploy/graal` : graal-api SEUL (`GRAAL_DATAWAREHOUSE_STARBURST_PULL_USERNAME`, `optional`) — ADR 0100, suites (2026-10-30) | **Facultatif.** Robot Harbor `robot$graal-starburst-puller`, en **lecture seule** sur le seul projet PRIVÉ `starburst-proxy` (proxy du registre Starburst). graal-api en fait `dw-<sig40(datawarehouse_id)>-pull` (`kubernetes.io/dockerconfigjson`, possédé par le Deployment coordinateur) dans le namespace du CLIENT, seulement pour une image sous `registry.example.com/starburst-proxy/`. Absent alors que l'image est sous ce préfixe : `starburst` répond 501 `datawarehouse.starburst` | Robot Harbor (posé par l'infra) |
| `STARBURST_PULL_PASSWORD` | idem (`GRAAL_DATAWAREHOUSE_STARBURST_PULL_PASSWORD`) | Secret du robot ci-dessus. Rotatable : les moteurs créés après le redémarrage de graal-api prennent la nouvelle valeur (un moteur existant garde son Secret de pull) | idem |
| `STARBURST_LICENCE` | chart `deploy/graal` : graal-api SEUL, monté en FICHIER (`/etc/graal/starburst/starburstdata.license` → `GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE`, volume `optional`, seulement si `api.starburst.enabled`) — 2026-10-30 | **Facultatif.** Le fichier de licence Starburst Enterprise de l'exploitant (JSON signé), recopié par graal-api dans le Secret du moteur. Absent ou vide : `starburst` reste en 501. graal-api ne lit pas sa date : une licence **expirée** (celle du coffre de dev l'est depuis le 2024-10-22) n'est pas refusée par graal, c'est SEP qui refuse alors ses fonctions sous licence | — |
| `EDGE_SIGNING_KEY` | chart `deploy/graal` : graal-api SEUL (`GRAAL_EDGE_SIGNING_KEY`, `optional`) — ADR 0085, lot E1 (2026-10-19) ; câblage du chart au lot E3 | Clé privée de la PLATEFORME qui signe les commandes edge (PEM EC **P-256**, PKCS#8 ou SEC1 : `openssl ecparam -name prime256v1 -genkey -noout \| openssl pkcs8 -topk8 -nocrypt`). Absente ou illisible : le mode agent est coupé et le dit au démarrage (jamais un refus de démarrer). Rotation : la nouvelle ici, l'ANCIENNE clé **publique** dans `GRAAL_EDGE_PREVIOUS_PUBLIC_KEYS` tant qu'elle signe des commandes non échues (24 h) | `EDGE_SIGNING_KEY` |
| `EDGE_ENDORSING_KEY` | chart `deploy/graal` : graal-api SEUL (`GRAAL_EDGE_ENDORSING_KEY`, `optional`) — protocole edge v1 §3.1 (revue sécurité, 2026-10-19) | **Facultatif.** Pendant une rotation, l'ANCIENNE clé privée de plateforme (PEM EC **P-256**) : elle signe **uniquement** la liste de `GET /api/v1/edge/keys` (endossement, que les devices enrôlés avant la rotation vérifient avec la clé qu'ils approuvent déjà), **jamais une commande**. Absente : la clé courante signe la liste. Illisible : ignorée, journal ERROR. À retirer une fois tous les devices passés à la nouvelle clé | `EDGE_ENDORSING_KEY` |
| `EDGE_BROKER_PASSWORD` | chart `deploy/graal` : graal-api (`GRAAL_EDGE_BROKER_PASSWORD`, `optional`) et le broker RabbitMQ (utilisateur interne) — ADR 0085, lot E3 | Mot de passe du compte AMQP **interne** de graal-api sur le broker (`GRAAL_EDGE_BROKER_USERNAME`, défaut `graal-api`), jamais délégué au hook HTTP. `openssl rand -base64 32` | `EDGE_BROKER_PASSWORD` |
| `TRINO_S3_ACCESS_KEY_ID` | chart `deploy/graal` : Trino (`s3.aws-access-key` du catalogue Iceberg) | Utilisateur RGW **dédié** au bucket des tables Iceberg (`trino.catalog.warehouse`, défaut `graal-iceberg`) — pas le compte d'administration S3 | `TRINO_S3_ACCESS_KEY_ID` |
| `TRINO_S3_SECRET_ACCESS_KEY` | idem | Secret du compte ci-dessus | `TRINO_S3_SECRET_ACCESS_KEY` |
| `STORAGE_STS_ACCESS_KEY_ID` | chart `deploy/graal` : graal-api SEUL (`GRAAL_STORAGE_STS_ACCESS_KEY`, `optional`, rendue seulement si `api.s3.sts.enabled`) — [ADR 0101](../docs/adr/0101-identifiants-temporaires-des-runs-par-sts.md), 2026-11-01 | **Facultative tant que STS est coupé.** Utilisateur RGW **dédié** `graal-sts`, sans bucket ni droit propre, SEUL principal en qui le rôle `graal-run` a confiance : graal-api fait `AssumeRole` avec lui pour chaque run qui lit une bibliothèque ou un staging hadoop. Armé sans elle : graal-api refuse de démarrer en la nommant. Rotatable (`radosgw-admin key create`/`rm`) : les identifiants déjà émis restent valides jusqu'à leur expiration | — |
| `STORAGE_STS_SECRET_ACCESS_KEY` | idem (`GRAAL_STORAGE_STS_SECRET_KEY`) | Secret du compte ci-dessus | — |
| `ICEBERG_CATALOG_SIGNING_KEY` | chart `deploy/graal` : graal-api SEUL (`GRAAL_ICEBERG_CATALOG_SIGNING_KEY`, `optional`, posée quand `polaris.enabled`) — [ADR 0087](../docs/adr/0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md), ADR 0084 §2 | Clé **ES256 (EC P-256)** de l'émetteur OIDC interne que Polaris croit (graal-api administre Polaris sous `root` avec elle : aucun secret de Polaris n'existe). PEM PKCS#8 **en base64 sur une ligne** : `openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 \| base64 -w0`. Hors P-256 ou illisible : graal-api refuse de démarrer ; absente : l'émetteur répond 501 et rien n'est projeté. Rotatable : les jetons émis (10 min) cessent de valoir, Polaris relit le JWKS | `ICEBERG_CATALOG_SIGNING_KEY` |
| `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` | chart `deploy/graal` : graal-api SEUL (`GRAAL_ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY`, `optional`) — ADR 0084, revue de sécurité du lot 1, 2026-10-20 | Rotation de la clé de l'émetteur : l'ANCIENNE valeur de `ICEBERG_CATALOG_SIGNING_KEY`, posée pendant que la nouvelle prend sa place ; sa partie publique reste dans le JWKS (jamais signante) le temps que ses jetons (10 min) expirent, puis on la retire. Absente : aucune clé précédente | `ICEBERG_CATALOG_PREVIOUS_SIGNING_KEY` |
| `POLARIS_TRINO_CLIENT_SECRET` | chart `deploy/graal` : graal-api (`GRAAL_ICEBERG_TRINO_CLIENT_SECRET`, `optional`) ET Trino en mode `trino.catalog.type: rest` (credential OAuth2 du catalogue, gardée) | Secret du client technique `trino-catalog` (le catalogue de Trino sur Polaris, ADR 0087). `openssl rand -hex 32` | `POLARIS_TRINO_CLIENT_SECRET` |
| `POLARIS_S3_ACCESS_KEY_ID` | chart `deploy/graal` : Polaris (`AWS_ACCESS_KEY_ID`, gardée par son `preflight-secrets`) ET graal-api (`GRAAL_ICEBERG_POLARIS_S3_ACCESS_KEY`, `optional`, LECTURE des métadonnées seulement) | Compte RGW avec lequel Polaris fait AssumeRole pour vendre des identifiants bornés à la table (ADR 0087) ; le rôle STS du bucket doit lui faire confiance | `POLARIS_S3_ACCESS_KEY_ID` |
| `POLARIS_S3_SECRET_ACCESS_KEY` | idem (`AWS_SECRET_ACCESS_KEY`, `GRAAL_ICEBERG_POLARIS_S3_SECRET_KEY`) | Secret du compte ci-dessus | `POLARIS_S3_SECRET_ACCESS_KEY` |

### `POSTGRES_PASSWORD` : surtout ne pas le créer dans Infisical

**Corrigé au S1.** Le S0 rangeait `POSTGRES_PASSWORD` dans Infisical `/app`, au même titre que les
30 autres clés. C'était l'héritage du legacy, où la base était configurée à la main. C'est faux sur
le paved road, et le créer quand même ne produit rien de visible — juste une clé morte et la
croyance que la base est configurée.

La base est un CR `postgresql` de l'opérateur Zalando : c'est **l'opérateur qui génère** le mot de
passe de chaque rôle et l'écrit dans un Secret qu'il nomme lui-même
(`<user>.<cluster>.credentials.postgresql.acid.zalan.do`). Le chart le monte par `secretKeyRef`
dans `env:` du conteneur (helper `graal.postgresEnv`), et **`env:` l'emporte sur `envFrom:`** : une
valeur Infisical serait ignorée en silence. Deux sources de vérité pour le même secret, dont une
ignorée, c'est une rotation qui casse l'application sans que rien ne la relie à sa cause.

Même chose pour Keycloak (`KC_DB_USERNAME`, `KC_DB_PASSWORD`).

Décision : [`../docs/adr/0003-le-mot-de-passe-postgresql-vient-de-l-operateur.md`](../docs/adr/0003-le-mot-de-passe-postgresql-vient-de-l-operateur.md).
Contrepartie connue : une rotation du mot de passe demande un redémarrage manuel des pods —
l'annotation `secrets.infisical.com/auto-reload` ne suit que les secrets Infisical.

### Le garde `preflight-secrets` du chart

Le chart `deploy/graal` porte un initContainer `preflight-secrets` qui échoue **en nommant la clé
manquante**, au lieu de laisser un `<no value>` arriver jusqu'à l'application
([`../docs/adr/0005-garde-contre-les-secrets-no-value.md`](../docs/adr/0005-garde-contre-les-secrets-no-value.md)).
Il porte une liste de 7 clés critiques.

**Ce fichier et cette liste doivent être tenus en face l'un de l'autre** : ajouter ou retirer une
variable critique côté backend sans toucher au garde, c'est retrouver le `<no value>` qu'il existe
précisément pour empêcher.

### Écarts de nommage à trancher (SECRETS-NAMING.md)

| Nom retenu | Écart | Proposition |
|---|---|---|
| `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `S3_ADMIN_*` | `ACCESS_KEY_ID` / `SECRET_ACCESS_KEY` ne sont pas dans le vocabulaire TYPE figé | Ajouter les deux TYPE à `SECRETS-NAMING.md` (c'est la convention des SDK AWS/S3, déjà citée en exemple dans le document) — **action de Vincent** sur le worktree infra |

## 2. Ce que l'application lit (S3) — **l'autre bout du pont**

> **À quoi sert cette section.** Le montage de la plateforme sur k3d a mesuré l'écart : sur les
> **22 clés** du ConfigMap du chart, **4** étaient lues par l'application ; sur les **7** du garde
> `preflight-secrets`, **1** ; sur les **2** clés `env:`, **0**. Le chart suivait la §1, qui décrit
> le coffre ; l'application, elle, lit des noms préfixés `GRAAL_`. **Décision : le chart s'aligne
> sur l'application** ([ADR 0013](../docs/adr/0013-le-chart-s-aligne-sur-l-application.md)) — et
> pour qu'il puisse le faire, il faut que la liste des noms côté application existe quelque part et
> soit exacte. La voici.
>
> Elle **ne remplace pas la §1** : une clé Infisical garde son nom dans le coffre, c'est le chart
> qui la présente à l'application sous le nom que celle-ci attend.
>
> **Il n'y a que deux sources de configuration** : `app/src/main/resources/application.yml` et
> `graal-defaults.yml`, plus l'environnement (`feign-loopback.yml`, la troisième, a disparu au C6).
> Toute variable qui n'apparaît pas dans l'une des deux n'est lue par personne.
>
> **Piège de précédence, mesuré dans le journal du pod** : l'ordre réel est
> `systemEnvironment > graal-defaults.yml > feign-loopback.yml > application.yml` (le troisième a
> disparu au C6 ; la règle vaut pour les deux qui restent). Un fichier
> **importé** par `spring.config.import` l'emporte donc sur celui qui l'importe. `graal-defaults.yml`
> portait `spring.mail.helo` et `spring.mail.nameservers` avec un défaut **vide** : il écrasait les
> défauts sensés d'`application.yml` et `MailUtils` se retrouvait sans résolveur DNS. Corrigé — et
> la règle est écrite dans le fichier : ne jamais déclarer dans `graal-defaults.yml` une clé
> qu'`application.yml` déclare aussi.

### 2.1 Base de données

| Variable | Défaut | Sens |
|---|---|---|
| `GRAAL_DB_HOST` | `localhost` | Hôte PostgreSQL |
| `GRAAL_DB_PORT` | `5432` | Port |
| `GRAAL_DB_NAME` | `graal` | Base |
| `GRAAL_DB_USERNAME` | `graal` | Rôle |
| `GRAAL_DB_PASSWORD` | *(vide)* | Mot de passe — **vient de l'opérateur Zalando**, jamais d'Infisical (cf. la section dédiée plus haut) |
| `GRAAL_DB_SSL_MODE` | `prefer` | **Une base Zalando refuse toute connexion en clair** (Spilo écrit `hostnossl all all all reject`). `prefer` négocie TLS quand le serveur l'offre et retombe en clair sinon : le seul réglage qui marche à la fois contre Spilo et contre le Postgres nu de `dev/compose.yaml`. Poser `require` là où la base est gérée |
| `GRAAL_DB_POOL_MAX_ACQUIRE_TIME` | `5s` | Attente maximale d'une connexion du pool R2DBC ; au-delà, **503 `DATABASE_BUSY`** (2026-10-03 : il n'y avait **aucun pool** jusque-là) |
| `GRAAL_DB_POOL_MAX_CREATE_CONNECTION_TIME` | `10s` | Ouverture d'une connexion (TLS compris) |
| `GRAAL_DB_POOL_MAX_VALIDATION_TIME` | `2s` | Validation d'une connexion à l'emprunt |
| `GRAAL_DB_LOCK_TIMEOUT` | `5s` | `lock_timeout` des sessions R2DBC : une requête qui attend un verrou (migration, `VACUUM FULL`) échoue en **503 `DATABASE_BUSY`** au lieu d'attendre sans limite |
| `GRAAL_DB_STATEMENT_TIMEOUT` | `30s` | `statement_timeout` des sessions R2DBC : au-delà, **504 `DATABASE_TIMEOUT`**. Ne vise ni Liquibase ni `ReplicaBus` (JDBC) |
| `GRAAL_R2DBC_URL` | composée des cinq ci-dessus | Surcharge complète de l'URL R2DBC |
| `GRAAL_JDBC_URL` | *(vide → dérivée de l'URL R2DBC)* | URL JDBC des migrations. `sslMode` y devient `sslmode` : pgjdbc ne lit que la minuscule |

### 2.2 Migrations

| Variable | Défaut | Sens |
|---|---|---|
| `GRAAL_LIQUIBASE_ENABLED` | `true` | Joue les 9 changelogs au démarrage (`graal.systems.app.liquibase`). `spring.liquibase.enabled` reste à `false` **à dessein** : Boot ne sait construire qu'UN `SpringLiquibase`, graal en a neuf |
| `GRAAL_LIQUIBASE_CONTEXTS` | `graal` | Contexte de seed. Les contextes du legacy ne sont pas utilisables (`backend/SECURITY.md` §4) |
| `GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED` | `true` | Liquibase n'est pas lancé si la base a déjà joué jusqu'au bout exactement ces changelogs (empreinte SHA-256 dans `s_system.migration_fingerprint`, écrite après succès ; 3 à 5 s gagnées par démarrage). `false` le temps d'un démarrage pour tout rejouer après une retouche de la base à la main ([ADR 0103](../docs/adr/0103-demarrage-rapide-cache-aot-jdk-avant-graalvm-natif.md)) |
| `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `GRAAL_SEED_USER_PASSWORD`, `LOKI_PASSWORD` | *(vides)* | **Paramètres de changelog**, pas des variables applicatives : ce sont les `${…}` que citent les changelogs du legacy. Sans préfixe `GRAAL_` **à dessein** — le nom doit être celui écrit dans le changelog. Le contexte `graal` n'en a besoin d'aucun |

### 2.3 Keycloak

| Variable | Défaut | Sens |
|---|---|---|
| `GRAAL_KEYCLOAK_URL` (ou `KEYCLOAK_AUTH_ENDPOINT`) | *(vide)* | Origine **publique** de Keycloak. L'`iss` attendu est `<origine>/realms/<realm>` |
| `GRAAL_KEYCLOAK_ISSUERS` | `${GRAAL_KEYCLOAK_URL}` | CSV des origines acceptées comme émetteur |
| `GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL` | *(vide)* | Origine interne (vue depuis un pod) |
| `GRAAL_KEYCLOAK_JWKS_ENDPOINT` | `${GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL}` | Où **télécharger** les clés publiques. Ne change **pas** l'émetteur accepté |
| `GRAAL_KEYCLOAK_ADMIN_REALM` | `master` | Realm de provisionnement |
| `GRAAL_KEYCLOAK_ADMIN_CLIENT_ID` | `admin-cli` | Chemin legacy (grant `password`) |
| `GRAAL_KEYCLOAK_ADMIN_USERNAME`, `GRAAL_KEYCLOAK_ADMIN_PASSWORD` | *(vides)* | Compte de provisionnement. **Secrets** |
| `GRAAL_KEYCLOAK_UI_CLIENT_ID` | *(vide)* | `graal-ui` |
| `GRAAL_KEYCLOAK_UI_REDIRECT_URIS` | *(vide → `*`, en WARN)* | CSV des URL de la console (l'hôte applicatif puis ses alias, `api.ingress.aliases`) : posées sur `graal-ui` à la création d'un realm tenant, et AJOUTÉES (redirection `/*`, origine web, retour de déconnexion explicite ; jamais retirées) à tous les realms existants par `KeycloakRealmSync` (ADR 0128) |
| `GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS` | `false` | Grant `password` (ROPC) sur le client **public** |
| `GRAAL_KEYCLOAK_PROXY_CLIENT_ID` | *(vide)* | `proxy` (oauth2-proxy des espaces de travail) |
| `GRAAL_KEYCLOAK_AGENT_CLIENT_ID` | `graal-agent` | L'« Application graal » de chaque tenant — l'identité des agents MCP |
| `GRAAL_KEYCLOAK_LOGIN_THEME`, `GRAAL_KEYCLOAK_EMAIL_THEME` | `keycloak` | **S5.** Thèmes posés sur chaque realm tenant. Le legacy écrivait `clarity` en dur, absent du Keycloak 26 : la page se rend quand même avec le thème natif, mais Keycloak journalise `ERROR … Failed to find LOGIN theme clarity` à **chaque** requête (mesuré). `graal` quand le thème de `web/tools/keycloak-theme` est monté |
| `GRAAL_KEYCLOAK_FEDERATED_CLIENT_ID`, `GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET` | *(vides)* | `graal-broker`. **Secret** |
| `GRAAL_ADMIN_REALM` | `graal-admin` | Utilisé seulement pour composer `internal.access-token-uri` par défaut |
| `GRAAL_RBAC_ADMIN_REALM_ROLE` | `platform-admin` | Rôle realm exigé sur les jetons **machine** du realm plateforme |

### 2.4 Services et divers

| Variable | Défaut | Sens |
|---|---|---|
| `GRAAL_API_PORT` | `8080` | Port d'écoute de l'API (`server.port`) |
| `GRAAL_MANAGEMENT_PORT` | *(vide)* ; `8081` dans l'image et le chart | Port de l'actuator (`management.server.port` : health, info, prometheus). Vide = le même port que l'API (boucle locale). L'image (`ENV` du Dockerfile) et le chart (`api.managementPort`) posent `8081` : sondes et VMPodScrape y vont, aucune route publique ; sur le port de l'API, `/actuator/**` répond 401. Défaut vide, pas `8080` : un `--server.port=0` ouvrirait sinon un second serveur sur 8080 |
| `GRAAL_API_DOCS_PUBLIC` | `false` | **D3 (2026-10-27).** `graal.system.api-docs.public` : `true` = le contrat de la documentation interactive (`GET /api/v1/docs/openapi.json`) se lit SANS jeton. La page `/api/v1/docs` et ses fichiers sont publics dans tous les cas. Le chart ne l'émet que si `api.docs.public: true` |
| `GRAAL_LOG_FORMAT` | `plain` | Format des journaux (`graal.logging.format`, `LoggingEnvironmentPostProcessor`) : `plain` (texte, boucle locale), `ecs`, `logstash` ou `gelf` (une ligne JSON par événement, MDC compris : `traceId`, `tenant_id`, `principal_type`, `principal_id`, `project_id`, `route`). Vide = `plain` ; inconnu = refus de démarrer. Le chart pose `ecs` (`api.logging.format`) |
| `GRAAL_STORAGE_STS_ENABLED` | `false` | [ADR 0101](../docs/adr/0101-identifiants-temporaires-des-runs-par-sts.md) (2026-11-01). `graal.storage.sts.enabled` : un run qui lit une bibliothèque fichier ou le staging hadoop reçoit des identifiants TEMPORAIRES (AssumeRole, politique de session bornée aux objets qu'il nomme, en lecture) au lieu des clés permanentes du locataire. Chart : `api.s3.sts.enabled`. Armé sans `GRAAL_STORAGE_STS_ENDPOINT`, `_ACCESS_KEY` ou `_SECRET_KEY` : refus de démarrer |
| `GRAAL_STORAGE_STS_ALLOW_UNTRUSTED` | `false` | ADR 0101. Avec STS armé : une infrastructure NON fiable reçoit ces identifiants bornés (bibliothèques, staging) au lieu d'un refus `INFRASTRUCTURE_NOT_TRUSTED`. Les clés d'un BUCKET (low-code, sortie SAS) restent refusées, un device aussi. Chart : `api.s3.sts.allowUntrusted` |
| `GRAAL_STORAGE_STS_ENDPOINT` | `GRAAL_S3_ENDPOINT_INTERNAL` | ADR 0101. Le STS, qui est le stockage des buckets couverts : un bucket servi ailleurs est refusé (400 `RUN_STORAGE_CREDENTIALS_REFUSED`), jamais servi en clés permanentes. Chart : `api.s3.sts.endpoint` |
| `GRAAL_STORAGE_STS_REGION` | `GRAAL_S3_REGION`, sinon `us-east-1` | ADR 0101. Région de signature |
| `GRAAL_STORAGE_STS_ROLE_ARN` | *(vide)* | ADR 0101. Le rôle UNIQUE de la plateforme sur RGW (`arn:aws:iam:::role/graal-run`) ; vide sur MinIO (droits de l'appelant ∩ session). Chart : `api.s3.sts.roleArn` |
| `GRAAL_STORAGE_STS_MAX_CONCURRENT` · `_RATE_PER_SECOND` · `_MAX_DURATION` · `_CIRCUIT_FAILURES` · `_CIRCUIT_OPEN` | `4` · `10` · `PT1H` · `5` · `PT30S` | ADR 0101. Plafonds DURS de la charge sur le STS, par réplique : appels simultanés, appels par seconde (au-delà de 5 s d'attente : 503 `RUN_STORAGE_CREDENTIALS_UNAVAILABLE` sans appel), durée demandée (≤ `max_session_duration` du rôle), disjoncteur. Métrique `graal.storage.sts.calls{outcome}` |
| `GRAAL_LOG_LEVEL` | *(vide)* | Niveau racine des journaux (`TRACE`…`ERROR`, `OFF`) ; vide = `INFO` d'`application.yml`. Chart : `api.logging.level` |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_IMAGE` | *(vide → 501 ; le chart pose `api.managedTrinoImage`, sinon l'image de son Trino)* | [ADR 0100](../docs/adr/0100-entrepots-geres-dans-le-namespace-du-client.md), lot 2 (2026-10-28) : image d'un Trino DÉDIÉ (`trino` avec `infrastructure_id`) dans le namespace du client. Projet PUBLIC de Harbor : aucun secret de tirage ne part chez le client (`graal/trino` est privé : 401 en anonyme, mesuré le 2026-10-28). Vide ou hors `registry.example.com/` : 501 `datawarehouse.managed-image` |
| `GRAAL_DATAWAREHOUSE_MANAGED_IMAGES_POSTGRESQL` · `_MYSQL` · `_MARIADB` | *(vide → 501)* | DP-1 (2026-11-12 ; avant, le proxy Docker Hub d'un exploitant codé en dur). Images des bases GÉRÉES (ADR 0100, lot 1). Vide : 501 `datawarehouse.managed-image`, jamais Docker Hub par défaut. Chart : `api.managedDatabaseImages` |
| `GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES` | *(vide : aucune contrainte)* | DP-1 (2026-11-12 ; avant, un registre d'exploitant codé en dur). Registres (préfixes, virgules) d'où les images des bases gérées et des moteurs dédiés DOIVENT venir — le miroir de la règle d'admission de l'exploitant, pour un 501 nommé plutôt qu'un pod refusé. Chart : `api.managedImageRegistries` |
| `GRAAL_RUNTIME_IMAGE_<NOM>` | *(vide → 501 `runtime-image/<nom>`)* | ADR 0016 ; DP-1 (2026-11-12 : avant, des images du registre d'un exploitant par défaut). La table type de job → image (`graal.runtime.images.*`). Chart : `api.runtimeImages`, références relatives à `global.imageRegistry` |
| `GRAAL_RUNTIME_ALLOWED_REGISTRIES` | *(vide : aucun)* | R0.5 ; DP-1 (2026-11-12 : avant, le registre d'un exploitant). Registres (préfixes, virgules) d'où un `docker_image` EXPLICITE d'un job peut venir ; hors liste : 400 `IMAGE_REGISTRY_NOT_ALLOWED`. Chart : `api.allowedRegistries`, sinon `<global.imageRegistry>/` |
| `GRAAL_RUNTIME_PUBLIC_IMAGE_PREFIX` | *(vide : aucun projet public)* | ADR 0083 lot L1 ; DP-1. Le projet PUBLIC des images de runtime : tiré sans identifiant, hors liste d'images du locataire, et seul admis par la politique locale par défaut d'un site edge. Chart : `<global.imageRegistry>/graal-runtime/` |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_VERSION` | `483` | ADR 0100, lot 2. Version AFFICHÉE d'un Trino dédié (celle de l'image) |
| `GRAAL_DATAWAREHOUSE_MANAGED_TRINO_MAX_WORKERS` | `4` | ADR 0100, lot 2. Plafond de `number_workers` d'un Trino dédié (0 = le coordinateur exécute) ; au-delà, 400 `DATAWAREHOUSE_INVALID` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ENGINE_ROTATION_ENABLED` | `true` | [ADR 0113](../docs/adr/0113-le-trino-du-locataire-et-son-catalogue-iceberg.md), suite 3 (2026-11-10). `POST /datawarehouses/{id}/rotate` : secrets d'un Trino dédié EN MARCHE (secret Polaris, `graal_writer`, `graal_reader`) tournés, Secret réécrit, moteur redémarré. `false` : 501 `datawarehouse.engine-rotation` (la rotation au `start` d'un moteur arrêté reste). Le chart ne la pose pas |
| `GRAAL_KERBEROS_KDC_IMAGE` | *(vide → 501)* | ADR 0114, lot KG1 (2026-11-08). Image du KDC Kerberos géré d'un locataire (`runtime-images/kdc`, SHA publié par la CI). Vide : `/kerberos/kdc` et les connexions `kerberos_managed` répondent 501 `kerberos.kdc`. Chart : `api.kerberosKdc.image` |
| `GRAAL_DATASTORE_QDRANT_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages`)* | [ADR 0120](../docs/adr/0120-magasins-geres-graphe-vecteurs-recherche-et-replication.md), lot 3 (2026-11-14). Image des magasins gérés Qdrant (`POST /datastores`, `engine: qdrant`). Vide ou hors `registry.example.com/` : 501 `datastore.qdrant`. Le chart ne la pose pas |
| `GRAAL_DATASTORE_QDRANT_P2P_TLS` | `true` | ADR 0120, lot 3. p2p entre pairs Qdrant en TLS mutuel sur le certificat du magasin. `false` : p2p en clair (entre membres seulement, NetworkPolicy) |
| `GRAAL_DATASTORE_SCALE_DOWN_ENABLED` | `false` | ADR 0120 §3, drapeau d'exécution (ADR 0107). `false` : un PATCH qui baisse `replication.replicas` répond 501 `datastore.scale-down` ; `true` : 501 `datastore.<engine>.scale-down` tant qu'aucun moteur ne sait drainer (lot 9) |
| `GRAAL_DATASTORE_MAX_STORAGE` | `1Ti` | ADR 0120. Plafond de `storage_size` d'un magasin géré (par réplique), sinon 400 `DATASTORE_INVALID` |
| `GRAAL_DATASTORE_OPENSEARCH_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages`)* | ADR 0120, lot 6 (2026-11-14). Image des magasins OpenSearch (toujours en cluster, plugin de sécurité, TLS transport et HTTP, `node.store.allow_mmap: false`). Vide ou hors des registres admis (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`) : 501 `datastore.opensearch`. Le chart ne la pose pas. **À vérifier sur les nœuds** : le bootstrap check `nofile ≥ 65535` (LimitNOFILE de containerd) |
| `GRAAL_DATASTORE_NEO4J_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages`)* | ADR 0120, lot 7. Image de Neo4j **Community** (une réplique, un compte). Vide ou hors des registres admis (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`) : 501 `datastore.neo4j` (Enterprise compris) |
| `GRAAL_DATASTORE_NEO4J_ENTERPRISE_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages`)* | ADR 0120, lot 7. Image de Neo4j **Enterprise** (BYOL), servie seulement si une licence est attestée pour le locataire (`PUT /tenants/{id}/datastore-engines/neo4j`) ; sans licence, vide ou hors des registres admis : 501 `datastore.neo4j-enterprise` |
| `GRAAL_DATASTORE_MILVUS_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages`)* | ADR 0120, lot 8. Image de Milvus **standalone** (une réplique). Le pod tourne en uid/gid 1000 avec le groupe SUPPLÉMENTAIRE 0 (l'image officielle ne se lit que par lui). Vide ou hors des registres admis (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`) : 501 `datastore.milvus` |
| `GRAAL_DATASTORE_ECPHORIA_IMAGE` | *(vide — DP-1 ; chart : `api.datastoreImages.ecphoria`)* | ADR 0120 et 0126, 2026-12-12. Image d'Ecphoria (famille `search`, uid 1000, REST sur 8432 — en HTTP clair par défaut —, groupe Raft au-delà d'une réplique). **À renseigner par l'opérateur** : une image dont la version porte l'API documentaire, épinglée par digest. Vide ou hors des registres admis (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`) : 501 `datastore.ecphoria` à la création, `available: false` dans `GET /datastore-engines` — c'est l'état par défaut, aucune image n'est épinglée |
| `GRAAL_DATASTORE_ECPHORIA_TLS` | `false` *(chart : `api.datastoreEcphoria.tls`, émis seulement à vrai)* | ADR 0126. Faux : le REST d'un magasin Ecphoria est en HTTP clair (`http://`). Vrai : le StatefulSet des magasins créés **ensuite** monte le certificat auto-signé du magasin et pose `ECPHORIA_GATEWAY__TLS__CERT_PATH` et `ECPHORIA_GATEWAY__TLS__KEY_PATH`, les sondes et l'adresse passent en `https://`, une liaison de job reçoit `<P>_SSLROOTCERT`. Les magasins déjà créés gardent leur adresse. À n'activer qu'avec une image d'Ecphoria qui sert ce TLS : prouvé par rendu de gabarit seulement |
| `GRAAL_DATASTORE_SCALE_DOWN_TIMEOUT` | `PT10M` | ADR 0120, lot 9. Attente bornée du drainage d'un membre, puis du départ de son pod, lors d'une descente d'échelle. **Depuis le lot 9**, `GRAAL_DATASTORE_SCALE_DOWN_ENABLED=true` DRAINE (Qdrant, OpenSearch, Neo4j Enterprise ; 501 `datastore.<engine>.scale-down` pour Milvus et Neo4j Community) — à laisser `false` tant que `DataStoreEnginesK3dLiveTest` n'est pas vert |
| `GRAAL_KERBEROS_KDCPROXY_PUBLIC_URL` | `public.urls.console` | ADR 0114, lot KG2c (2026-11-09). URL publique **https** de graal-api que joint un poste : `proxy_url` de `me/client-config` et `kdc = <url>/api/v1/kerberos/kdcproxy/<proxy_id>` du `krb5.conf` rendu. Pas https : aucun `proxy_url`. Le chart ne la pose pas : le défaut (la console, même hôte) suffit sur dev et prod |
| `GRAAL_KERBEROS_KDCPROXY_CONNECT_TIMEOUT` / `_TIMEOUT` / `_MAX_CONCURRENT` | `PT3S` / `PT10S` / `64` | Lot KG2c. Jambe TCP du relais KKDCP vers le Service du KDC : connexion, échange entier, échanges en vol par réplique (au-delà : 503 `KERBEROS_KDC_PROXY_BUSY`) |
| `GRAAL_KERBEROS_RATE_ME_PER_MINUTE` / `_PROXY_PER_CLIENT_PER_MINUTE` / `_PROXY_PER_USER_PER_MINUTE` / `_PROXY_PER_KDC_PER_MINUTE` / `_PROXY_GLOBAL_PER_MINUTE` | `30` / `60` / `60` / `600` / `3000` | Lot KG2c. Débits par minute et PAR RÉPLIQUE (429 `KERBEROS_RATE_LIMITED`) : `me/*` par (locataire, `sub`) ; le relais par adresse (`X-Real-IP`), par `proxy_id` d'UTILISATEUR (revue de DK1, 2026-12-06 : un `proxy_id` par utilisateur), par KDC (tous ses utilisateurs ensemble), pour les `proxy_id` inconnus. Seconde revue de DK1 (2026-12-07) : un AS-REQ d'un autre nom par le `proxy_id` d'un utilisateur ne compte plus que chez les inconnus |
| `GRAAL_KERBEROS_RATE_PROXY_PER_FORMER_KDC_KEY_PER_MINUTE` | `60` | Seconde revue de DK1 (2026-12-07). Débit par minute et par réplique de l'ANCIEN `proxy_id` d'un KDC (TGS-REQ seulement), compté par KDC HORS du budget `_PROXY_PER_KDC_PER_MINUTE` : quelques adresses qui envoient des TGS-REQ par cette clé n'épuisent plus le budget des utilisateurs du KDC |
| `GRAAL_KERBEROS_KDCPROXY_FORMER_KDC_KEY` | `deadline` | Seconde revue de DK1 (2026-12-07). `deadline` : l'ancien `proxy_id` d'un KDC n'est relayé que jusqu'à `s_system.kerberos_kdc.proxy_id_until` (instant du changelog `job-updates-2026-12-07-kerberos-dk1-revue-2`, soit le déploiement de cette version, + 12 h ; comparé à l'horloge de PostgreSQL), puis le leader le pose à NULL. `keep` : jamais retiré — à poser AVANT la date butoir pour garder le chemin KKDCP des postes Windows d'un AD en confiance (GPO `KdcProxy`, ADR 0114 précision du 2026-12-04) ; une clé retirée ne revient pas. Autre valeur : refus de démarrer |
| `GRAAL_KERBEROS_USER_RECONCILIATION_ENABLED` / `_INTERVAL` | `true` / `P1D` | Lot KG2c. Rapprochement quotidien, sur le leader, des principaux d'utilisateur avec Keycloak : un utilisateur supprimé du realm est révoqué |
| `GRAAL_KERBEROS_USER_SYNC_KDC_TIMEOUT` | `PT30S` | Revue de DK1 (2026-12-06). Durée maximale du tour d'UN KDC : au-delà, il est abandonné pour ce tour (un patch bloqué n'arrête plus les autres locataires), sa liste reste « à pousser » (`s_system.kerberos_kdc.principals_pending_since`) et le tour suivant la repousse |
| `GRAAL_KERBEROS_KDC_USER_MAX_LIFE` | `PT1H` (`PT8H` jusqu'au 2026-12-07) | Revue de DK1 (2026-12-06). Durée de vie MAXIMALE d'un ticket d'un principal d'UTILISATEUR (`-maxlife` des principaux `:sso` de l'image, variable `GRAAL_KDC_USER_MAXLIFE` du Deployment, posée seulement si elle diffère de 8 h, défaut de l'image). De `PT5M` à `PT10H`, minutes entières, sinon refus de démarrer. Un TGT émis avant une révocation sert jusqu'à sa fin (mesuré : ADR 0125) : c'est le délai réel d'une révocation. **Seconde revue (2026-12-07) : défaut 1 h** — chaque KDC reçoit la variable au premier patch qui suit la montée de version (premier `graal kinit`, run `kerberos_managed` ou tour qui change sa liste : un rollout sans coupure) ; un utilisateur relance `graal kinit` toutes les heures (PKINIT ; la session de la CLI, 30 min d'inactivité, aura en général expiré : `graal login` d'abord, device flow approuvé dans la session SSO du navigateur) ; exige l'image du KDC qui lit `GRAAL_KDC_USER_MAXLIFE` (une plus ancienne l'ignore, 8 h). Le chart ne la pose pas |
| `GRAAL_KERBEROS_USER_SYNC_ENABLED` / `_INTERVAL` | `true` / `PT1M` | Lot DK1 (ADR 0125). Synchronisation, sur le leader, des principaux d'utilisateur avec les personnes du locataire : créés d'avance (si `sso_users`), révoqués à la désactivation SCIM ou au verrouillage de la fiche, rétablis à la réactivation, un seul patch du KDC par tour. L'intervalle borne le délai de révocation (plus le rollout du KDC) ; `PT0S` ou `false` : création au premier certificat seulement |
| `GRAAL_KERBEROS_RUN_TICKET_LIFETIME` | *(vide : durée du KDC)* | ADR 0114, lot K1 (2026-11-22). Durée DEMANDÉE du ticket d'un run (ISO-8601, ≥ 60 s), rendue en `ticket_lifetime` du `krb5.conf` du run ; le sidecar `krb5-renew` renouvelle au tiers restant quelle que soit la durée. Réglage de banc (preuve du renouvellement) : le chart ne la pose pas |
| `GRAAL_CONNECTIONS_TEST_IN_RUN_KERBEROS_TIMEOUT` | `PT55S` | ADR 0114, lot K4 (2026-11-25). Attente du test d'une connexion KERBÉRISÉE (`hdfs`, `hive-metastore`, `kafka`), qui passe TOUJOURS par un run éphémère (pod, `kinit`, client JVM) quel que soit `GRAAL_CONNECTIONS_TEST_IN_RUN_ENABLED`. Sous les 60 s du contrôleur NGINX de l'ingress ; au-delà, `ok=false` à message fixe, le run se termine seul. Le chart ne la pose pas |
| `GRAAL_ORPHAN_SWEEP_INTERVAL` / `_TARGET_TIMEOUT` / `_MIN_AGE` | `PT6H` / `PT60S` / `PT1H` | 2026-11-25 (`OrphanRunObjectsSweeper`, dette du lot K4). Ménage PÉRIODIQUE, sur le leader, des objets Kubernetes orphelins de CHAQUE locataire (ceux qu'un `DELETE /jobs` a dû laisser sur une cible injoignable : objets d'un job ou d'un run que la base ne connaît plus, bornés par `tenant_id`) — le chemin de l'action `clean-tenant`, qui reste. `PT0S` coupe ; `_TARGET_TIMEOUT` borne chaque infrastructure ou device (une cible muette est nommée au journal et sautée ; vaut aussi pour l'action). `_MIN_AGE` (revue sécurité de K4, 2026-11-25) : un objet plus jeune n'est jamais visé, ni par le balayage ni par l'action — la ligne d'un run n'est visible qu'au commit de sa transaction, APRÈS la création de ses objets ; plancher 15 min (une valeur plus basse est relevée, WARN). Le balayage périodique exige EN PLUS qu'un job ou un run soit inconnu à deux passages successifs du même leader. Le chart ne les pose pas. Revue de K2/K4 (2026-11-25, mineur 2) : l'âge se mesure à la PLUS ANCIENNE de l'heure de graal-api et de celle de l'apiserver de la cible (en-tête `Date` de `GET /version`) — un apiserver de device en retard ne fait plus passer un run en création pour un orphelin ; heure de l'apiserver illisible : la cible est sautée et nommée au journal ; écart supérieur à `_MIN_AGE`/2 : avertissement |
| `GRAAL_KERBEROS_CLUSTER_CIDRS` | *(vide : `10.42.0.0/16,10.43.0.0/16,2001:cafe:42::/56,2001:cafe:43::/112`)* | Revue sécurité de K2/K4 (2026-11-25, mineur 4). Les CIDR des pods et des services du cluster des runs : le KDC d'un realm DÉCLARÉ (`/kerberos/realms`) qui y RÉSOUT est refusé au lancement du run (400 `RUN_CONNECTION_INVALID`, catalogue hive d'un moteur dédié : `DATAWAREHOUSE_INVALID`) **même si `GRAAL_CONNECTIONS_ALLOWED_CIDRS` ouvre la plage**. Défaut : ceux de k3s et RKE2 (dev et prod : kube-dns en `10.43.0.10`). Un autre cluster les pose : Cilium en IPAM `cluster-pool` (défaut amont `10.0.0.0/8`), kubeadm (services `10.96.0.0/12`), etc. — graal-api ne les lit pas (son Role ne voit pas les nœuds). `none` : aucune (geste d'exploitant ; le banc `kerberos-k0.sh --etapes identites` l'utilise, son DC Samba étant un pod du cluster des runs). Le chart ne la pose pas |
| `GRAAL_DATAWAREHOUSE_MANAGED_ADOPTED_CLUSTER_ENABLED` | `false` | [ADR 0119](../docs/adr/0119-graal-adopte-un-cluster-postgresql-zalando-existant.md) (2026-11-14). Adoption d'un cluster PostgreSQL Zalando existant : `POST /datawarehouses` (`engine: zalando`, `adopt`) et `POST /datawarehouses/{id}/promote`. `false` : 501 `datawarehouse.adopted-cluster`. Chart : `api.adoptedCluster.enabled` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_OPERATOR_NAMESPACE` | `postgres-operator` | ADR 0119. Namespace de l'opérateur Zalando, admis en entrée (8008, 5432) par la politique réseau d'un cluster adopté. Non confirmé sur dev et prod au 2026-11-14. Chart : `api.adoptedCluster.operatorNamespace` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_SPILO_IMAGE` | vide | ADR 0119 (2026-11-15). Image Spilo d'un cluster adopté (`spec.dockerImage`), celle de la source. Vide : l'image de l'opérateur, refusée par une admission « Harbor seulement » (CreateFailed mesuré sur dev). Chart : `api.adoptedCluster.spiloImage` |
| `GRAAL_DATAWAREHOUSE_MANAGED_ZALANDO_DEFAULT_VERSION` | `18` | ADR 0119 (2026-12-16). Majeure PostgreSQL d'un cluster adopté qui n'a ni `adopt.source_version` ni majeure lisible dans `adopt.s3_wal_path` (`.../wal/17`), et CIBLE de `POST /datawarehouses/{id}/upgrade` pour un cluster adopté promu. Un standby rejoue l'archive de sa source : sa majeure est celle de la source (donnée, sinon lue dans le chemin d'archive ; deux majeures qui se contredisent sont refusées en 400). L'image Spilo ci-dessus doit embarquer les binaires de la cible (Spilo N : N-3 à N). Ne change PAS un cluster existant. Chart : `api.adoptedCluster.defaultVersion` |
| `GRAAL_DATAWAREHOUSE_MANAGED_UPGRADE_JOB_DEADLINE_HOURS` · `_POLL_SECONDS` · `_FOLLOW_HOURS` | `12` · `10` · `14` | ADR 0100, addendum « montée de majeure » (2026-12-16). Délai du Job de copie d'une base PostgreSQL gérée ; pas et durée du suivi par graal-api (passée la durée, la montée continue sur le cluster et un nouvel appel de `upgrade` reprend le suivi). La CIBLE est la majeure de `GRAAL_DATAWAREHOUSE_MANAGED_IMAGES_POSTGRESQL` |
| `GRAAL_DATAWAREHOUSE_STARBURST_IMAGE` | *(vide → 501)* | ADR 0100, lot 2 (dette 53). Image Starburst Enterprise, par un registre admis (`GRAAL_DATAWAREHOUSE_MANAGED_IMAGE_REGISTRIES`, jamais docker.io). Vide ou hors des registres : `starburst` reste en 501 `datawarehouse.starburst` (raison dans le journal au démarrage) |
| `GRAAL_DATAWAREHOUSE_STARBURST_LICENCE_FILE` | *(vide → 501)* | ADR 0100, lot 2. CHEMIN d'un fichier de licence Starburst fourni par l'exploitant (monté depuis un Secret de la plateforme, jamais dans git ni en variable). Illisible ou vide : 501. **Secret** (le fichier) |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_USERNAME` | *(vide)* | ADR 0100, suites (2026-10-30). Robot du projet privé qui relaie le registre de Starburst (coffre `STARBURST_PULL_USERNAME`). Vide alors que l'image est sous `GRAAL_DATAWAREHOUSE_STARBURST_PULL_IMAGE_PREFIX` : 501. **Secret** |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_IMAGE_PREFIX` | *(vide : jamais de Secret de pull)* | DP-1 (2026-11-12 ; avant, le préfixe d'un exploitant codé en dur). Le projet PRIVÉ du registre sous lequel l'image Starburst exige l'identifiant ci-dessous. Chart : `api.starburst.pullImagePrefix` |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_PASSWORD` | *(vide)* | Secret du robot ci-dessus (coffre `STARBURST_PULL_PASSWORD`). **Secret** |
| `GRAAL_DATAWAREHOUSE_STARBURST_PULL_ALLOWED_USERNAMES` | `robot$graal-starburst-puller` | Revue de #466. Les comptes de pull Starburst admis (virgules). Un autre compte, ou celui des images de runtime privées (`GRAAL_RUNTIME_PRIVATE_PULL_USERNAME`) : 501, dit une fois au démarrage |
| `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` | `/opt/graal/drivers` | ADR 0094 : répertoire des pilotes JDBC fournis par l'EXPLOITANT, hors image — le pilote DB2 d'IBM (`jcc-*.jar`, licence IPLA non redistribuée par graal). Les `*.jar` du premier niveau sont chargés à la première utilisation ; redémarrer graal-api après un dépôt. Absent ou vide : un entrepôt `db2` répond 501 `datawarehouse.driver.db2` |
| `GRAAL_LOWCODE_URL` | `http://localhost:8000` | Racine du service low-code, **sans chemin** (`etl.url` et `urls.code.url`) |
| `GRAAL_MLFLOW_URL` | *(vide)* | Racine du serveur MLflow OSS **interne**, sans chemin (`graal.mlflow.url`), joint par le seul proxy `/mlflow/<locataire>/<projet>/**`. Vide : le proxy répond 501 `feature_disabled` « mlflow » |
| `GRAAL_AI_PLATFORM_PROVIDER_URL` | *(vide)* | URL de base (avec `/v1`) du serveur de modèles de la PLATEFORME, compatible OpenAI (composant `llm` du chart, ADR 0080). Vide : aucun modèle de plateforme, la passerelle ne sert que les fournisseurs déclarés par un locataire |
| `GRAAL_AI_PLATFORM_PROVIDER_KIND` | `ollama` | Type du serveur de plateforme (`openai`, `ollama`, `vllm`, `llamacpp`, `tgi`) : affiché, n'altère pas l'appel |
| `GRAAL_AI_PLATFORM_PROVIDER_API_KEY` | *(vide)* | Clé de l'amont de plateforme s'il en exige une (vLLM `--api-key`). Ollama n'en a pas. Secret : par Infisical si posée |
| `GRAAL_AI_PLATFORM_CHAT_MODELS` · `GRAAL_AI_PLATFORM_EMBEDDING_MODELS` | *(vide)* · `nomic-embed-text` | Modèles de la plateforme exposés sous leur nom amont, séparés par des virgules ; le premier de chaque liste est le défaut |
| `GRAAL_AI_DEFAULT_DAILY_TOKEN_LIMIT` | `200000` | Plafond de jetons par projet et par jour UTC sans budget écrit (`/llm/budgets/{projectId}`) |
| `GRAAL_AI_DEFAULT_MAX_TOKENS` · `GRAAL_AI_MAX_COMPLETION_TOKENS` | `512` · `4096` | `max_tokens` posé quand l'appelant n'en donne pas, et son plafond |
| `GRAAL_AI_UPSTREAM_TIMEOUT` | `PT180S` | Délai de réponse d'un serveur de modèles (un petit modèle sur CPU met des dizaines de secondes) |
| `GRAAL_INTERNAL_CLIENT_ID` | `graal-api` | Client des appels loopback résiduels |
| `GRAAL_INTERNAL_CLIENT_SECRET` | *(vide)* | **Secret** |
| `GRAAL_INTERNAL_ACCESS_TOKEN_URI` | composée | Point de jeton des appels loopback |
| `GRAAL_INGRESS_NAMESPACE` | *(vide)* | Namespace de l'ingress des espaces de travail |
| `GRAAL_PLATFORM_DOCKER_CONFIG_JSON` | *(vide)* | `dockerconfigjson` **en JSON brut** du compte de pull des images de runtime. **Secret** |
| `GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET` | *(vide)* | Clé des espaces de travail (ADR 0028). **Secret** |
| `GRAAL_PLATFORM_WORKSPACE_DOMAIN` | *(vide)* | Domaine des espaces : chacun servi sur `<id>.<domaine>` (ADR 0028). Vide : 501 |
| `GRAAL_PLATFORM_WORKSPACE_UPSTREAM` | `http://%s.%s.svc:8080` | Service d'un espace : `%s` = son nom `ws-<sig40>` (`Utils.workspaceResourceName`), puis le namespace des runs. Avant le 2026-10-03 : `%s-workspace` avec le seul `sig40`, un nom refusé par l'apiserver quand il commençait par un chiffre |
| `GRAAL_PLATFORM_IPS` | *(vide)* | Hérité du legacy. `GRAAL_PLATFORM_PORTS_YARN_IPC` est retirée le 2026-10-29 avec l'ancien rendu des ponts (ADR 0105, H0) |
| `GRAAL_S3_ADMIN_ACCESS_ID`, `GRAAL_S3_ADMIN_ACCESS_SECRET`, `GRAAL_S3_ADMIN_TYPE` | *(vides)* | Compte S3 d'administration. **Secrets**. `GRAAL_S3_ADMIN_TYPE` choisit l'adaptateur : `minio` (API d'administration MinIO ; sur SeaweedFS, repli documenté sur les identifiants d'administration) ou `ceph` (RGW admin) |
| `GRAAL_S3_ENDPOINT_INTERNAL` | *(vide → `GRAAL_S3_ENDPOINT`)* | **S5. Requis pour créer un locataire** : d'où `graal-api` et les pods joignent le stockage (`platform.default.metadatas.*-blob-storage-endpoint-internal`). Boucle locale : `http://seaweedfs:8333` ; k3d : `http://host.k3d.internal:8333`. Absent : `POST /tenants` → `TENANT_CONFIGURATION_ERROR`, nommé dans le journal |
| `GRAAL_S3_ENDPOINT` | *(vide → `GRAAL_S3_ENDPOINT_INTERNAL`)* | S5. L'URL publique du stockage, donnée aux utilisateurs (`*-blob-storage-endpoint`) |
| `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL` | `s3`, `us-east-1`, `true`, `false` | S5. Les autres défauts de plateforme posés sur chaque locataire (`*-blob-storage-type/-region/-path-style-access/-ssl`), lus par le scheduler et les adaptateurs de stockage |
| `GRAAL_SECRETS_SALT_KEY` | **aucun** | **S5. OBLIGATOIRE, NON ROTATABLE** — voir §1 et [ADR 0015](../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md). Le seul placeholder de l'application dont l'absence arrête le démarrage à dessein |
| `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` | **vide** (aucune rotation en cours) | Facultative, ADR 0039 — voir §1 |
| `GRAAL_SECRETS_EXTERNAL_PROVIDERS` | `azure-key-vault,hashicorp-vault,aws-secrets-manager` | ADR 0095 (2026-10-27). Les coffres externes qu'un locataire peut désigner (`PUT /secret-store`) ; un autre : 501 `secret-store/<fournisseur>`. Vide : aucun |
| `GRAAL_SECRETS_EXTERNAL_AMBIENT_IDENTITY` | `false` | ADR 0095. Vrai : un locataire peut utiliser l'identité du pod graal-api (identité managée Azure, chaîne par défaut AWS). **Seulement chez un client seul locataire** : sur une plateforme partagée, elle prêterait les droits de la plateforme. Faux : 501 `secret-store/ambient-identity` |
| `GRAAL_SECRETS_EXTERNAL_TIMEOUT` | `PT20S` | ADR 0095. Borne de chaque appel au coffre externe ; au-delà, 502 `SECRET_STORE_UNAVAILABLE` |
| `GRAAL_ALTCHA_HMAC_KEY` | *(vide → 501 `altcha`)* | SEC-8 (2026-10-06). Clé du défi ALTCHA des tickets sans compte, traduite depuis `ALTCHA_HMAC_KEY` du coffre (§1). Vide : `GET /tickets/challenge` → 501 et aucun ticket sans compte ; < 32 caractères : refus de démarrer |
| `GRAAL_ALTCHA_MAX_NUMBER`, `GRAAL_ALTCHA_EXPIRES` | `100000`, `10m` | Coût du travail demandé au navigateur, et durée de validité d'un défi (usage unique, registre `s_system.single_use`) |
| `GRAAL_STARBURST_*` | *(vides)* | Clés héritées du DWH Starburst legacy (`graal-defaults.yml`), lues seulement par la branche legacy de `KubernetesDataWarehouseSchedulerAdapter`, qui répond 501 avant de s’en servir : Starburst passe par `GRAAL_DATAWAREHOUSE_STARBURST_IMAGE` et `…_LICENCE_FILE` (ADR 0100, lot 2) |
| `GRAAL_CANALS_TEAMS_WEBHOOK` | *(vide)* | Webhook Teams. **Secret** (le secret est dans le chemin de l'URL) |
| `GRAAL_BILLING_MODE` | `self-hosted` | [ADR 0089](../docs/adr/0089-facturation-a-l-usage-en-saas-abonnement-au-vcpu-chez-le-client.md). Le modèle de facturation : `self-hosted` (installation chez le client : refacturation interne, écritures de factures, paiements, moyens de paiement et Stripe de l'éditeur en 501 `billing.editor-invoicing`) ou `saas` (graal.systems : facturation à l'usage, factures mensuelles automatiques). Toute autre valeur arrête le démarrage ; vide vaut `self-hosted`. Valeur du chart (`billing.mode`, `saas` dans `values-dev.yaml` et `values-prod.yaml`) |
| `GRAAL_BILLING_INVOICES_AUTO_ENABLED` | `true` | ADR 0089. En `saas` seulement : la réplique leader émet le 1er (à partir de 2 h UTC, `graal.billing.invoices.auto.delay`) la facture du mois clos de chaque locataire souscrit. `false` la coupe ; sans effet en `self-hosted`. Non émise par le chart |
| `GRAAL_QUOTA_RUNS_CPU_MAX` | `8` | Décision D6 (2026-10-27). Plafond PAR DÉFAUT d'un locataire, en vCPU, pour la somme de ses runs en cours et de ses espaces de travail en marche (`runs.cpu.max`) ; remplace la limite de la ligne `default` de `s_system.quota`. Une ligne de portée `tenant`, posée par l'administrateur de la plateforme (`PUT /tenants/{tenantId}/quotas/runs.cpu.max`), l'emporte. Entier > 0, sinon (vide compris) le démarrage s'arrête en nommant la variable. Valeur du chart (`api.runQuotas.cpu`, refusée au rendu sinon) |
| `GRAAL_QUOTA_RUNS_MEMORY_MAX` | `16` | Décision D6. Même chose en Gio (`runs.memory.max`). Valeur du chart (`api.runQuotas.memoryGi`) |
| `GRAAL_BILLING_SUBSCRIPTION_VCPU` | *(vide → inconnu)* | ADR 0089 (chantier 5). Les vCPU de l'abonnement annuel souscrit auprès de l'éditeur, affichés par la page « Abonnement » (`GET /subscription-usage`, `self-hosted`, administrateur de la plateforme) à côté du quota CPU du namespace des runs et du pic alloué. Un nombre strictement positif, sinon le démarrage s'arrête en nommant la variable. Valeur du chart (`billing.subscription.vcpu`, refusée au rendu si ce n'est pas un nombre > 0) |
| `GRAAL_PAYMENT_METHOD_GATE` | `false` | Arme la garde « moyen de paiement valide » avant chaque run |
| `GRAAL_STRIPE_SECRET_KEY`, `GRAAL_STRIPE_WEBHOOK_SECRET` | *(vides → fournisseur manuel)* | L01 (2026-10-10, ADR 0036). Stripe, facultatif : traduites depuis `STRIPE_SECRET_KEY` et `STRIPE_WEBHOOK_SECRET` du coffre (§1). Vides : `/stripe/public-key` et `/stripe/create-setup-intent` servent le fournisseur MANUEL, `/stripe/webhook` répond 501 `billing.stripe`. **Secrets** |
| `GRAAL_SIGNUP_INVITATION_SECRET` | *(vide → inscription fermée, 501 à l'émission)* | D9 (2026-11-15). Clé des invitations, traduite depuis `SIGNUP_INVITATION_SECRET` du coffre (§1). < 32 caractères : refus de démarrer. **Secret** |
| `GRAAL_STRIPE_ALLOW_LIVE` | `false` | D9 (2026-11-15). Garde-fou : une clé Stripe live (`sk_live_…`) est refusée au démarrage tant que ce drapeau n'est pas `true`. Posé explicitement à `false` en dev et en prod (Stripe reste en mode test) |
| `GRAAL_STRIPE_PUBLIC_KEY` | *(vide)* | Clé publiable Stripe (`pk_…`), rendue à la console par `GET /stripe/public-key`. Pas un secret : valeur du chart (`api.billing.stripePublicKey`) |
| `GRAAL_STRIPE_API_BASE` | `https://api.stripe.com` | Racine de l'API Stripe ; un faux serveur dans les tests |
| `GRAAL_BILLING_ISSUER_NAME`, `_ADDRESS`, `_POSTAL_CODE`, `_CITY`, `_COUNTRY`, `_VAT_ID` | *(vides)* | L01 (ADR 0037). L'émetteur imprimé sur les factures PDF (`graal.billing.us`). Valeurs du chart (`api.billing.issuer.*`), pas du coffre |
| `GRAAL_BILLING_BANK_NAME`, `GRAAL_BILLING_BANK_IBAN`, `GRAAL_BILLING_BANK_BIC` | *(vides)* | Le compte où virer une facture (fournisseur manuel) : imprimé sur la facture et rendu par `GET /stripe/public-key`. Vides : « coordonnées à demander à l'émetteur » |
| `GRAAL_BILLING_SEPA_CREDITOR_IDENTIFIER` | *(vide)* | L'identifiant créancier SEPA (ICS) de l'émetteur, imprimé sur les mandats et les factures prélevées |
| `GRAAL_BILLING_ISSUER_SIREN`, `GRAAL_BILLING_ISSUER_EMAIL` | *(vides)* | L01 vague 2 (ADR 0038). SIREN et adresse électronique de l'émetteur, portés par le XML Factur-X (BT-30, BT-34) : exigés par les règles françaises de la facturation électronique (BR-FR). Valeurs du chart (`api.billing.issuerSiren`, `issuerEmail`) |
| `GRAAL_BILLING_SIGNING_KEYSTORE`, `GRAAL_BILLING_SIGNING_KEYSTORE_PASSWORD` | *(vides → clé générée et scellée)* | La clé de signature PAdES des factures, traduite depuis le coffre (§1). **Secrets** |
| `GRAAL_CONSOLE_URL` | `http://localhost:5173` | L'adresse de la console, lien des courriels (`public.urls.console`, `console_url` des gabarits). Le chart pose l'hôte de l'application. Avant le 2026-10-10, jamais posée : les courriels de facturation échouaient sur ce lien absent |
| `GRAAL_EDGE_ENABLED` | `false` | ADR 0085 : l'edge événementiel. Faux : aucun bean AMQP, l'application démarre sans broker, `/api/v1/edge/*` répond 501 et un run vers un device agent 400 `EDGE_DISABLED` |
| `GRAAL_EDGE_SIGNING_KEY` · `GRAAL_EDGE_PREVIOUS_PUBLIC_KEYS` | *(vides)* | La clé de signature des commandes (§1, **secret**) et les clés publiques précédentes (PEM, séparées par des virgules) |
| `GRAAL_EDGE_ENDORSING_KEY` | *(vide)* | La clé privée qui endosse la liste des clés (§3.1, **secret**, facultative) : l'ancienne clé pendant une rotation ; vide, la clé courante signe la liste |
| `GRAAL_EDGE_ENDORSING_KEY_REVOKED` | `false` | Vrai après une FUITE de l'ancienne clé (protocole edge v1 §3.1, « Fuite de A », 2026-11-11) : `GRAAL_EDGE_ENDORSING_KEY` signe la liste de `GET /edge/keys` SANS y figurer — les devices la retirent à leur relecture suivante (≤ 1 h). Chart : `edge.endorsingKeyRevoked` |
| `GRAAL_EDGE_BROKER_HOST`, `_PORT`, `_VHOST`, `_USERNAME`, `_PASSWORD`, `_SSL` | `localhost`, `5672`, `/`, `graal-api`, *(vide)*, `false` | Le broker RabbitMQ (AMQP 0.9.1 vers `amq.topic`, file quorum `graal.edge.events`). Le mot de passe est un **secret** (§1) |
| `GRAAL_EDGE_BROKER_AUTO_STARTUP` | `true` | Faux : ni le consommateur des événements ni l'éditeur des commandes ne démarrent seuls (tests, maintenance du broker) |
| `GRAAL_EDGE_MQTT_URL` | *(vide → `wss://<hôte de GRAAL_DEVICES_API_ENDPOINT>/mqtt`)* | L'URL MQTT rendue aux devices à l'enrôlement |
| `GRAAL_EDGE_RUN_NOT_AFTER` | `PT24H` | Échéance d'une commande run : au-delà, le device ne lance pas et le run passe `failed` (`RUN_EXPIRED`) |
| `GRAAL_EDGE_LOGS_MAX_LINES_PER_RUN` · `GRAAL_EDGE_ENROLLMENT_CODE_TTL` | `10000` · `PT24H` | Plafond des journaux envoyés gardés par run ; durée de vie d'un code d'enrôlement |
| `GRAAL_EDGE_LOGS_MAX_BYTES_PER_RUN` · `GRAAL_EDGE_LOGS_LATE_AFTER_TERMINAL` | `8388608` · `PT10M` | Plafond en OCTETS des journaux envoyés par run (en plus des lignes) ; un lot reçu plus tard que ce délai après le statut terminal du run est refusé |
| `GRAAL_EDGE_RETENTION` | `P30D` | Rétention des journaux envoyés (à leur heure de réception), des événements reçus (idempotence) et des commandes closes |
| `GRAAL_EDGE_EVENTS_DELIVERY_LIMIT` | `10` | `x-delivery-limit` de la file quorum `graal.edge.events` : au-delà, le message part en dead-letter `graal.edge.events.dlq` (le consommateur rend un échec transitoire par `basic.reject`, seul compté) |
| `GRAAL_EDGE_AGENT_IMAGE` | *(vide)* | L'image de l'agent edge que `GET /api/v1/edge/install.sh` déploie en pod sur le k3s du site, **épinglée par digest** (`^[a-z0-9][A-Za-z0-9.:_/-]*@sha256:[0-9a-f]{64}$`). Vide ou d'une autre forme (ERROR au démarrage) : le script exige `--image`. Remplace `graal.edge.agent-package` (installation pip, retirée) |
| `GRAAL_EDGE_BROKER_AUTH_CACHE_TTL_MS` | `15000` | Le cache d'authentification du broker (`auth_cache.cache_ttl`, émis par le chart depuis `edge.authCacheTtlMs`). La révocation d'un device (dette 61) supprime ses files de session MQTT — ce qui coupe sa connexion — puis le refait après ce délai + 2 s : une reconnexion dans la fenêtre du cache retrouverait sinon une décision `allow` |
| `GRAAL_EDGE_BROKER_HOOK_PORT` | `0` | Port DÉDIÉ du hook du broker (`/internal/edge/broker/*`). `0` : servi sur le port de l'API, comme avant. `> 0` : servi SEULEMENT là, et le port de l'API rend 404 sur tout `/internal/**` (une NetworkPolicy réserve ce port au broker) |
| `GRAAL_DEVICES_API_ENDPOINT` | *(vide)* | L'URL de l'API telle que les devices la joignent (ADR 0027) ; paramètre aussi `install.sh` et la commande d'installation edge (vide : pas de commande, `install.sh` en 400 `EDGE_DISABLED`) |
| `GRAAL_RUN_NAMESPACE` | `graal-run` | Namespace des charges de travail. **Reçu, jamais créé** : `Namespace` est cluster-scoped et les droits du scheduler y sont bornés |
| `GRAAL_INFRASTRUCTURES_KUBECONFIG_ALLOWED_SERVERS` | *(vide)* | Apiservers (URL exactes, séparées par des virgules) qu'un administrateur de locataire peut viser par le kubeconfig d'une infrastructure privée, en plus des adresses publiques (2026-10-23, `KubeconfigServerPolicy`). L'administrateur de la plateforme n'y est pas soumis. Une infrastructure peut nommer son namespace (`target.namespace`) : sinon `GRAAL_RUN_NAMESPACE` |
| `GRAAL_RUNNER_SERVICE_ACCOUNT` | `graal-runner` | ServiceAccount des pods de job, fourni par la plateforme. Le scheduler ne crée plus ni SA, ni RoleBinding, ni pull secret par job |
| `GRAAL_RUN_NETWORK_POLICY_ENABLED` | `true` | ADR 0019 : une NetworkPolicy par run, créée avant ses pods et possédée par son Job. Exige `networkpolicies` create/delete dans le Role (PR infra #756) ; sans ce droit, le run échoue avant son Job. `false` : aucun isolement, dit au démarrage |
| `GRAAL_RUN_NETWORK_POLICY_DNS_NAMESPACE` | `kube-system` | Namespace de CoreDNS (`k8s-app=kube-dns`), seule sortie DNS du run |
| `GRAAL_RUN_NETWORK_POLICY_PLATFORM_NAMESPACE`, `GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS` | `graal`, `8080` | graal-api et Keycloak, joints par le run (ports séparés par `+`) |
| `GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS` | *(vide)* | Sorties par adresse (S3 / RGW) : `<cidr>:<port>[+<port>]`, séparées par des virgules. Dev : `10.0.40.1/32:80+443,10.0.40.10/32:7480`. Une entrée sans port est refusée au démarrage |
| `GRAAL_OTEL_EXPORTER_OTLP_ENDPOINT` | *(vide)* | ADR 0053 : racine OTLP/HTTP du collecteur de traces de graal-api (`/v1/traces` ajouté). Vide : traces produites (identifiants, propagation W3C), **jamais exportées** |
| `GRAAL_OTEL_TRACES_SAMPLER_RATIO` | `0.1` | Part des traces RACINES échantillonnées (`management.tracing.sampling.probability`), le parent décidant pour ses enfants (parent-based). `1.0` pour une démonstration ou un diagnostic. Défaut `1.0` jusqu'au 2026-10-19 |
| `GRAAL_OTEL_RUNS_EXPORTER_OTLP_ENDPOINT` | *(vide)* | Le collecteur tel qu'un pod de `graal-run` le joint (`graal.otel.runs.endpoint`) : `OTEL_EXPORTER_OTLP_ENDPOINT` des pods de run. Vide : `OTEL_*_EXPORTER=none`. **Exige une entrée de `GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS`** couvrant son adresse et son port — sinon la NetworkPolicy du run bloque l'export, et graal-api le dit au démarrage (WARN) |

### 2.5 Courrier

| Variable | Défaut | Sens |
|---|---|---|
| `GRAAL_SMTP_HOST` | `localhost` | Hôte SMTP |
| `GRAAL_SMTP_PORT` | `587` | Port |
| `GRAAL_SMTP_USERNAME` | *(vide)* | Compte. **Un seul nom** depuis le S3 : `smtp.user` lisait `GRAAL_SMTP_USER` pendant que `spring.mail` lisait `GRAAL_SMTP_USERNAME` — deux noms pour la même valeur, donc un SMTP à moitié configuré selon celui qu'on posait. `GRAAL_SMTP_USER` reste accepté en repli |
| `GRAAL_SMTP_PASSWORD` | *(vide)* | Mot de passe. **Secret** |
| `GRAAL_SMTP_AUTH` | `false` | `mail.smtp.auth`. Était **en dur à `true`** : Jakarta Mail refusait alors de se connecter sans mot de passe, et `/actuator/health` tombait DOWN dès que le SMTP n'était pas configuré |
| `GRAAL_SMTP_STARTTLS` | `false` | `mail.smtp.starttls.enable` — « utilise STARTTLS **si** le serveur l'annonce ». Ne garantit donc **rien** à lui seul |
| `GRAAL_SMTP_STARTTLS_REQUIRED` | `false` | `mail.smtp.starttls.required` — **refuse** la connexion si le serveur n'annonce pas STARTTLS. Sans elle, Jakarta Mail retombe en clair et envoie quand même `AUTH LOGIN` : le mot de passe du relais part en clair. Mesuré le 2026-09-26 contre Mailpit (qui n'annonce pas STARTTLS) : l'indicateur `mail` restait **UP** avec `enable: true` seul. `true` sur dev et prod |
| `GRAAL_SMTP_HEALTH_ENABLED` | `false` | Contrôle de santé du courrier. Il **ouvre une connexion SMTP** : une fonction non configurée ne doit pas rendre la plateforme malade |
| `GRAAL_SMTP_HELO` | `graal.systems` | HELO |
| `GRAAL_SMTP_CONNECT_TIMEOUT_MS` / `GRAAL_SMTP_READ_TIMEOUT_MS` / `GRAAL_SMTP_WRITE_TIMEOUT_MS` | `10000` | `mail.smtp.connectiontimeout` / `timeout` / `writetimeout`. Jakarta Mail n'a **aucun délai** par défaut : un relais muet bloquait l'envoi sans fin, et `POST /invoices` avec lui (2026-10-26) |
| `GRAAL_DNS_RESOLVERS` | `1.1.1.1,9.9.9.9` | Résolveurs DNS de `MailUtils` (vérification des MX). **`GRAAL_SMTP_NAMESERVERS` n'est plus lu du tout** : il vivait dans `graal-defaults.yml`, avec un défaut vide, et — précédence oblige — il écrasait ce défaut-ci par du vide. La clé a été supprimée, pas déplacée |

### 2.6 Ce que le S3 change pour `deploy/check-env-contract.py`

Le contrôle échoue quand une **dérogation devient obsolète**. Trois de ses entrées le sont
maintenant :

| Entrée | Pourquoi elle ne tient plus |
|---|---|
| `EMIS_SANS_LECTEUR["GRAAL_RUN_NAMESPACE"]` | **Le backend la lit** (`graal.run.namespace`, `NamespaceUtils`). La dérogation est à **retirer** |
| `EMIS_SANS_LECTEUR["GRAAL_RUNNER_SERVICE_ACCOUNT"]` | **Le backend la lit** (`graal.run.service-account`, `KubernetesJobSchedulerAdapter#prepareServiceAccount`). À **retirer** |
| `LU_SANS_EMISSION_ATTENDUE["GRAAL_SEED_USER_PASSWORD"]` | La justification (« les seeds Liquibase ne tournent pas, `spring.liquibase.enabled: false` ») est **caduque** : les migrations tournent. La conclusion tient — le contexte de seed `graal` ne pose **aucun** utilisateur — mais la raison est à réécrire |

Deux autres entrées restent valides avec une **motivation à corriger** :

| Entrée | Correction |
|---|---|
| `LU_SANS_EMISSION_ATTENDUE["GRAAL_PLATFORM_DOCKER_CONFIG_JSON"]` | Elle dit « le backend s'en sert pour poser un pull secret dans le namespace de run ». **Ce n'est plus vrai pour les jobs** : `KubernetesJobSchedulerAdapter` ne crée plus ce Secret. Les adaptateurs *workspace*, *stream*, *datawarehouse* et *endpoint* le font encore — S6/S7 |
| `NOMS_HORS_PLACEHOLDER` / relaxed binding | Inchangé |

Et **une clé supprimée** : `GRAAL_SMTP_NAMESERVERS` n'est plus lue. Si le chart l'émet, elle bascule
en « émis sans lecteur ».

**S5 (chantier 11)** : sept variables de plus sont lues, toutes avec un défaut sauf une —
`GRAAL_SECRETS_SALT_KEY` (obligatoire, garde explicite au démarrage) ; `GRAAL_S3_ENDPOINT_INTERNAL`,
`GRAAL_S3_ENDPOINT`, `GRAAL_S3_TYPE`, `GRAAL_S3_REGION`, `GRAAL_S3_PATH_STYLE_ACCESS`, `GRAAL_S3_SSL`
(défauts de plateforme S3) ; `GRAAL_KEYCLOAK_LOGIN_THEME`, `GRAAL_KEYCLOAK_EMAIL_THEME`. Le chart doit
émettre au moins les deux premières ; `GRAAL_SMTP_NAMESERVERS` reste supprimée.

Les variables nouvellement lues par l'application au S3, **toutes avec un défaut** (donc sans risque de
« Could not resolve placeholder ») : `GRAAL_DB_HOST`, `GRAAL_DB_PORT`, `GRAAL_DB_NAME`,
`GRAAL_DB_SSL_MODE`, `GRAAL_JDBC_URL`, `GRAAL_LIQUIBASE_ENABLED`, `GRAAL_LIQUIBASE_CONTEXTS`,
`GRAAL_RUN_NAMESPACE`, `GRAAL_RUNNER_SERVICE_ACCOUNT`, `GRAAL_RBAC_ADMIN_REALM_ROLE`,
`GRAAL_PAYMENT_METHOD_GATE`, `GRAAL_SMTP_AUTH`, `GRAAL_SMTP_STARTTLS`, `GRAAL_SMTP_HEALTH_ENABLED`,
`GRAAL_KEYCLOAK_AGENT_CLIENT_ID`, `GRAAL_KEYCLOAK_UI_REDIRECT_URIS`,
`GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS`, `GRAAL_KEYCLOAK_JWKS_ENDPOINT`, `GRAAL_CONSOLE_URL`,
`S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`, `LOKI_PASSWORD`.

### 2.7 Faut-il renommer côté application ?

**Non, sauf les deux doublons ci-dessus, déjà corrigés.** Le préfixe `GRAAL_` est le seul espace de
noms de l'application (58 variables sur 61 le portent) ; le renommer coûterait 61 lignes de chart
pour ne rien gagner. Les trois exceptions — `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`,
`LOKI_PASSWORD` — ne sont pas des variables applicatives mais des **paramètres de changelog** :
leur nom doit être celui écrit dans le changelog, préfixer les casserait.

**Un point à traiter côté `deploy/`, pas ici** : Kubernetes injecte des liens de service dans tous
les pods du namespace, et le Service `graal-keycloak-http` produit `GRAAL_KEYCLOAK_HTTP_PORT`,
`GRAAL_KEYCLOAK_HTTP_SERVICE_HOST`… — **le même espace de noms**. Aucune collision aujourd'hui,
mais un Service nommé `graal-keycloak` produirait `GRAAL_KEYCLOAK_PORT`, et une variable injectée
par le kubelet écraserait celle du ConfigMap sans un mot. Le correctif est `enableServiceLinks:
false` sur le pod, pas un renommage de 61 variables.

### 2.8 Les deux legs du legacy

| Variable | Où | Sens |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | partout | Les profils actifs par défaut ont été retirés au S0 |
| `POSTGRES_PASSWORD` | `*/server/…/platform-*.yml` | **Le monolithe ne charge plus ces fichiers.** Voir la section dédiée : le mot de passe vient de l'opérateur Zalando, par `secretKeyRef` dans `env:` |

## 3. Variables présentes mais inertes — état S0

| Variable | Où | Pourquoi inerte |
|---|---|---|
| `GRAAL_PROXY_TCP_PORT`, `GRAAL_PROXY_HTTP_PORT`, `GRAAL_CATALOG_ID` | `system/extensions/kubernetes-scheduler/.../templates/metastore.proxy.config.yaml.ftl`, dans un bloc `<#noparse>` | Configuration **du pod** proxy Hive metastore, pas du backend. Le module `meta/proxy` n'a pas été importé (Thrift) ; le template reste pour ne pas casser la génération du ConfigMap. Déjà ainsi dans le legacy |
| `PULSAR_AUTH_TOKEN` | `system/extensions/kubernetes-scheduler/.../templates/{job,pod}.yaml.ftl` | Dans des blocs FreeMarker **commentés** (`<#-- -->`). Le jeton JWT en clair du legacy a été remplacé par le placeholder. À nommer `PULSAR_TOKEN` si la lignée Pulsar est réactivée |

## 4. Points ouverts

1. ~~**Substitution dans Liquibase.**~~ **Fait au S3.** Les quatre `${…}` que citent les changelogs
   du legacy sont câblés sur `graal.liquibase.parameters.*` (`S3_ACCESS_KEY_ID`,
   `S3_SECRET_ACCESS_KEY`, `GRAAL_SEED_USER_PASSWORD`, `LOKI_PASSWORD`) : c'est par là, et
   seulement par là, que Liquibase substitue — il ne lit **pas** l'environnement. Le contexte de
   seed `graal` n'en a besoin d'aucun, ses CSV n'en portent aucun (`SeedGraalContextTest` le
   vérifie) ; les contextes du legacy, si.
2. ~~**`VAULT_TOKEN`**~~ **Fermé au S5 ([ADR 0015](../docs/adr/0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md)).**
   Les secrets d'un locataire sont chiffrés en base avec `GRAAL_SECRETS_SALT_KEY` ; Infisical n'est
   pas utilisé (il donnerait à `graal-api` un droit d'écriture qu'il n'a pas). L'adaptateur Vault
   reste derrière le port `TenantSecretStore`, sans aucun Vault pour le servir ; `VAULT_TOKEN`
   n'est lu par personne et peut être retiré du coffre.
3. **`insightsDbPassword`** (base interne du DWH Starburst) est désormais **tiré au hasard à chaque
   rendu** (`RandomStringUtils.randomAlphanumeric(32)`) au lieu d'être figé : pas de variable
   d'environnement, mais pas de persistance non plus — à revoir quand le DWH sera réactivé.
