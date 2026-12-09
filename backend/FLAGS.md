# backend/FLAGS.md — les 96 configurations auto, et les drapeaux qu'elles deviennent

Produit au S1 par la conversion des 95 `META-INF/spring.factories` vers l'idiome Boot 4,
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.

## Pourquoi cette conversion n'était pas optionnelle

`AutoConfigurationImportSelector` de Boot 4.1.1 ne lit **que** le fichier `.imports` :

```java
ImportCandidates importCandidates = ImportCandidates.load(this.autoConfigurationAnnotation, getBeanClassLoader());
```

Un `spring.factories` portant `EnableAutoConfiguration=` n'est plus lu du tout — il n'y a ni
avertissement ni erreur. Les 96 configurations auraient disparu **en silence**, ce qui est
exactement le mode de panne que `docs/plan-relance.md` redoutait pour le renommage des FQCN.

## Ce qui a été fait, et ce qui ne l'a pas été

| | |
|---|---|
| **Fait** | 95 `spring.factories` supprimés, 95 `.imports` écrits, 96 classes conservées à l'identique |
| **Pas fait** | les classes restent annotées `@Configuration` et non `@AutoConfiguration`. `@AutoConfiguration` implique `@Configuration(proxyBeanMethods = false)` : le poser sur 96 classes d'un coup changerait la sémantique des appels entre méthodes `@Bean` sans qu'aucun test ne le couvre. Le sélecteur de Boot 4 n'exige pas l'annotation ; elle ne sert qu'aux indications d'ordre (`before`/`after`) |
| **Pas fait** | le remplacement par un `@Import` explicite depuis le module `app`. `app` n'existe pas encore (c'est l'étape S1 de `.claude/agents/java-merge.md`, le collapse des 10 services). Le tableau ci-dessous **est** l'inventaire à reprendre à ce moment-là : une ligne = un `@Import` = un drapeau |

## Le tableau

Colonne « drapeau proposé » : nom pressenti pour la propriété qui coupera la fonction (contrat
stable : une fonction coupée répond **501 `feature_disabled`**, jamais 404). Une ligne barrée : la
configuration est importée sans drapeau depuis le C7 (voir la dernière section).


### `billing` — 4 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `billing/api` | `graal.systems.billing.ApiConfiguration` | ~~`graal.billing.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `billing/domain` | `graal.systems.billing.domain.DomainConfiguration` | `graal.billing.domain.enabled` |
| `billing/extensions/jdbc-billing-storage` | `graal.systems.billing.jdbc.BillingStorageConfig` | `graal.billing.jdbc-billing-storage.enabled` |
| `billing/extensions/rest-api` | `graal.systems.billing.api.RestApiConfig` | `graal.billing.rest-api.enabled` |

### `code` — 4 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `code/api` | `graal.systems.code.ApiConfiguration` | ~~`graal.code.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `code/domain` | `graal.systems.code.domain.DomainConfiguration` | `graal.code.domain.enabled` |
| `code/extensions/etl-interpreter` | `graal.systems.code.etl.EtlCodeInterpreterConfig` | `graal.code.etl-interpreter.enabled` |
| `code/extensions/rest-api` | `graal.systems.code.api.RestApiConfig` | `graal.code.rest-api.enabled` |

### `firewall` — 5 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `firewall/api` | `graal.systems.firewall.ApiConfiguration` | ~~`graal.firewall.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `firewall/domain` | `graal.systems.firewall.domain.DomainConfiguration` | `graal.firewall.domain.enabled` |
| `firewall/extensions/common-rest-api` | `graal.systems.firewall.api.common.CommonRestApiConfig` | `graal.firewall.common-rest-api.enabled` |
| `firewall/extensions/jdbc-firewall-storage` | `graal.systems.firewall.storage.jdbc.FirewallStorageConfig` | `graal.firewall.jdbc-firewall-storage.enabled` |
| `firewall/extensions/rest-api` | `graal.systems.firewall.api.RestApiConfig` | `graal.firewall.rest-api.enabled` |

### `iam` — 6 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `iam/api` | `graal.systems.iam.ApiConfiguration` | ~~`graal.iam.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `iam/domain` | `graal.systems.iam.domain.DomainConfiguration` | `graal.iam.domain.enabled` |
| `iam/extensions/jdbc-iam-storage` | `graal.systems.iam.jdbc.IdentityAndUserStorageConfig` | `graal.iam.jdbc-iam-storage.enabled` |
| `iam/extensions/keycloak-adapter` | `graal.systems.iam.keycloak.KeycloakConfiguration` | `graal.iam.keycloak-adapter.enabled` |
| `iam/extensions/rest-api` | `graal.systems.iam.api.RestApiConfig` | `graal.iam.rest-api.enabled` |
| `iam/scim` | `graal.systems.iam.scim.ScimApiConfiguration` | `graal.iam.scim.enabled` — provisionnement SCIM d'un locataire ([ADR 0121](../docs/adr/0121-provisionnement-scim-des-utilisateurs-et-groupes-d-un-locataire.md), 2026-11-16), vrai par défaut |

### `meta` — 4 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `meta/api` | `graal.systems.meta.ApiConfiguration` | ~~`graal.meta.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `meta/domain` | `graal.systems.meta.domain.DomainConfiguration` | `graal.meta.domain.enabled` |
| `meta/extensions/jdbc-meta-storage` | `graal.systems.meta.jdbc.MetaStorageConfig` | `graal.meta.jdbc-meta-storage.enabled` |
| `meta/extensions/rest-api` | `graal.systems.meta.api.RestApiConfig` | `graal.meta.rest-api.enabled` |

### `notification` — 7 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `notification/api` | `graal.systems.notification.ApiConfiguration` | ~~`graal.notification.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `notification/domain` | `graal.systems.notification.domain.DomainConfiguration` | `graal.notification.domain.enabled` |
| `notification/extensions/jdbc-notification-registry` | `graal.systems.notification.jdbc.NotificationRepositoryConfig` | `graal.notification.jdbc-notification-registry.enabled` |
| `notification/extensions/rest-api` | `graal.systems.notification.api.RestApiConfig` | `graal.notification.rest-api.enabled` |
| `notification/extensions/simple-mail-provider` | `graal.systems.notification.mail.SimpleMailConfig` | `graal.notification.simple-mail-provider.enabled` |
| `notification/extensions/teams-webhook-provider` | `graal.systems.notification.teams.TeamsWebhookConfig` | `graal.notification.teams-webhook-provider.enabled` |
| `notification/extensions/websocket` | `graal.systems.notification.websocket.WebSocketConfig` | `graal.notification.websocket.enabled` |

### `shared` — 9 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `shared/common` | `graal.systems.common.SharedCommonConfig` | `graal.shared.common.enabled` — **plus un drapeau depuis le 2026-11-05** (ADR 0107, lot 6) |
| `shared/jdbc-core` | `graal.systems.jdbc.r2dbc.ProtectedLiquibaseConfiguration` | `graal.shared.jdbc-core.enabled` — **plus un drapeau depuis le 2026-11-05** (ADR 0107, lot 6) |
| `shared/jdbc-core` | `graal.systems.jdbc.r2dbc.R2dbcConfiguration` | `graal.shared.jdbc-core.enabled` — **plus un drapeau depuis le 2026-11-05** (ADR 0107, lot 6) |
| `shared/kubernetes-core` | `graal.systems.k8s.CoreKubernetesConfig` | `graal.shared.kubernetes-core.enabled` |
| `shared/netty-common` | `graal.systems.netty.NettyConfiguration` | `graal.shared.netty-common.enabled` — **plus un drapeau depuis le 2026-11-05** (ADR 0107, lot 6) |
| `shared/public-ips` | `graal.systems.network.PublicIpServiceManagerConfiguration` | `graal.shared.public-ips.enabled` |
| `shared/rbac-security` | `graal.systems.security.rbac.RbacSecurityConfiguration` | ~~`graal.shared.rbac-security.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `shared/rest-api-security` | `graal.systems.rest.security.RestApiSecurityConfig` | ~~`graal.shared.rest-api-security.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `shared/vault-adapter` | `graal.systems.vault.VaultConfiguration` | `graal.shared.vault-adapter.enabled` |

### `support` — 4 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `support/api` | `graal.systems.support.ApiConfiguration` | ~~`graal.support.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `support/domain` | `graal.systems.support.domain.DomainConfiguration` | `graal.support.domain.enabled` |
| `support/extensions/jdbc-support-registry` | `graal.systems.support.jdbc.SupportRepositoryConfig` | `graal.support.jdbc-support-registry.enabled` |
| `support/extensions/rest-api` | `graal.systems.support.api.RestApiConfig` | `graal.support.rest-api.enabled` |

### `system` — 17 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `system/api` | `graal.systems.system.ApiConfiguration` | ~~`graal.system.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `system/domain` | `graal.systems.system.domain.DomainConfiguration` | `graal.system.domain.enabled` |
| `system/extensions/admin-rest-api` | `graal.systems.system.api.admin.AdminRestApiConfig` | `graal.system.admin-rest-api.enabled` |
| `system/extensions/api-docs` | `graal.systems.system.doc.ApiDocConfiguration` | `graal.system.api-docs.enabled` |
| `system/extensions/baremetal-k8s` | `graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig` | `graal.system.baremetal-k8s.enabled` |
| `system/extensions/common-rest-api` | `graal.systems.system.api.common.CommonRestApiConfig` | `graal.system.common-rest-api.enabled` |
| `system/extensions/data-rest-api` | `graal.systems.system.api.data.DataRestApiConfig` | `graal.system.data-rest-api.enabled` |
| `system/extensions/jdbc-job-storage` | `graal.systems.system.storage.job.jdbc.JobStorageConfig` | `graal.system.jdbc-job-storage.enabled` |
| `system/extensions/jdbc-secret-storage` | `graal.systems.system.storage.secret.jdbc.SecretStorageConfig` | `graal.system.jdbc-secret-storage.enabled` |
| `system/extensions/jdbc-timeline` | `graal.systems.system.timeline.local.TimelineConfig` | `graal.system.jdbc-timeline.enabled` |
| `system/extensions/kubernetes-scheduler` | `graal.systems.system.scheduler.k8s.KubernetesConfig` | `graal.system.kubernetes-scheduler.enabled` |
| `system/extensions/remote-code` | `graal.systems.system.code.remote.CodeConfig` | `graal.system.remote-code.enabled` |
| `system/extensions/rest-api` | `graal.systems.system.api.RestApiConfig` | `graal.system.rest-api.enabled` |
| `system/extensions/s3-data-blob-storage` | `graal.systems.system.blob.s3.S3DataBlobStorageConfig` | `graal.system.s3-data-blob-storage.enabled` |
| `system/extensions/s3-library-blob-storage` | `graal.systems.system.blob.s3.S3LibraryBlobStorageConfig` | `graal.system.s3-library-blob-storage.enabled` |
| `system/extensions/s3-model-blob-storage` | `graal.systems.system.blob.s3.S3ModelBlobStorageConfig` | `graal.system.s3-model-blob-storage.enabled` |
| `system/extensions/s3-project-blob-storage` | `graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig` | `graal.system.s3-project-blob-storage.enabled` |

### `tenant` — 6 configurations

| Module Maven | Classe de configuration | Drapeau proposé |
|---|---|---|
| `tenant/api` | `graal.systems.tenant.ApiConfiguration` | ~~`graal.tenant.api.enabled`~~ **sans drapeau depuis le C7** (configuration vide) |
| `tenant/domain` | `graal.systems.tenant.domain.DomainConfiguration` | `graal.tenant.domain.enabled` |
| `tenant/extensions/jdbc-tenant-registry` | `graal.systems.tenant.jdbc.TenantRegistryConfig` | `graal.tenant.jdbc-tenant-registry.enabled` |
| `tenant/extensions/keycloak-identity-adapter` | `graal.systems.tenant.identity.IdentityConfiguration` | `graal.tenant.keycloak-identity-adapter.enabled` |
| `tenant/extensions/kubernetes-platform-adapter` | `graal.systems.tenant.adapter.kubernetes.KubernetesPlatformAdapter` | `graal.tenant.kubernetes-platform-adapter.enabled` |
| `tenant/extensions/rest-api` | `graal.systems.tenant.api.RestApiConfig` | `graal.tenant.rest-api.enabled` |

**Total : 65 configurations dans 64 modules.** (96 dans 95 au S1 ; le chantier C3 du 2026-09-27 a retiré les 8 `*/extensions/remote-tenant-registry`, remplacées par les ponts en mémoire de `app/.../bridge/TenantRegistryBridges.java`, et leurs drapeaux ; le chantier C6, le même jour, les 14 autres `*/extensions/remote-*` — remplacés par les ponts `IamBridges`, `NotificationBridges`, `BillingBridges`, `MetaBridges` et `FirewallBridges` du même paquet — et les 9 `clients/*` Feign, avec leurs 23 drapeaux. `system/extensions/remote-code` reste : il parle au service low-code, pas à l'API.)

**Cascades (C7, 2026-09-28).** Trois drapeaux en coupent d'autres. Deux parce que leurs handlers
injectent le `TenantWebArgumentResolver` d'un module `common-rest-api` : couper
`graal.system.common-rest-api` coupe aussi `graal.system.rest-api` et `graal.system.data-rest-api` ;
couper `graal.firewall.common-rest-api` coupe aussi `graal.firewall.rest-api`. Leurs routes tombent
alors dans le repli du contrat (501). Le troisième parce que l'ordonnanceur et le bare-metal ne
savent rien faire sans client Kubernetes : couper `graal.shared.kubernetes-core` coupe aussi
`graal.system.baremetal-k8s` et `graal.system.kubernetes-scheduler`, dont les ports répondent alors
501. Ce que chaque drapeau fait réellement une fois à `false` est mesuré par
`FeatureFlagsContractTest` (module `app`), ligne par ligne dans
`app/src/test/resources/flags/drapeaux.tsv`.

## Au C7 (2026-09-28) : 53 drapeaux, et ce que chacun fait à `false`

**Onze configurations ne sont plus sous drapeau** (barrées ci-dessus) : les neuf `ApiConfiguration`,
`RbacSecurityConfiguration` et `RestApiSecurityConfig` ne définissent aucun bean — au plus un
`@PostConstruct` qui enregistre BouncyCastle. Leur drapeau à `false` ne coupait rien, et aucune
opération ne pouvait répondre 501 : c'était un interrupteur qui ment. Elles restent importées (leur
module porte les ports et les modèles dont les autres ont besoin) ; aucune fonction n'est retirée.
`FeatureFlagsContractTest#everyFlagCutsSomething` refuse désormais un drapeau dont la configuration
est vide.

Mesure du 2026-09-28 (`FeatureFlagsContractTest`, 55 cas, 0 échec ; PostgreSQL local jetable, le
chemin Testcontainers n'ayant pas pu être rejoué, Docker du poste muet) :

| Observation | Drapeaux | Comment |
|---|---|---|
| **501 par une opération HTTP** | 47 | le repli du contrat (module REST coupé), `DisabledModulePorts` (tout port d'un module coupé que plus rien ne fournit : domaines, stockages JDBC, adaptateurs), `DisabledModuleAdapters` (S3, IP publiques, canaux `mail` et `teams`), `DisabledRoutes` (`/push`, `/docs/**`) |
| **501 au port** | 2 | `system.remote-code` et `tenant.kubernetes-platform-adapter` : leur seul appelant exige un système absent du harnais (service low-code ; API d'administration de Keycloak), le port lui-même est appelé |
| **fonction annexe** | 1 | `system.jdbc-timeline` : l'écriture de l'activité est un effet de bord que le domaine ignore en erreur (20 appels sur 20) — `PATCH /projects/{id}` répond 200, l'activité n'est pas écrite. Sa lecture (`GET /activities`) n'a aucun routeur : repli 501, drapeau actif ou non |
| **socle proposé** | 3 | `shared.common` (ne démarre pas : `PlatformDefaultConfig`, `FreemarkerRenderer`, des classes que tout le monde injecte), `shared.jdbc-core` (la connexion R2DBC ; coupée, l'auto-configuration de Boot la remplace), `shared.netty-common` (le journal d'accès) : aucune opération ne peut répondre 501 |

**Décision attendue de Vincent** : déclarer ces trois drapeaux « socle, non désactivables » (retirer
leur `@ConditionalOnProperty`, comme pour les onze configurations vides), ou dire quelle opération
chacun doit couper. Tant qu'elle n'est pas prise, leurs lignes restent des écarts figés dans
`drapeaux.tsv`.
