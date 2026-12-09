# ADR 0089 — Un seul moteur d'usage, deux modèles : facturation à l'usage en SaaS, abonnement au vCPU et refacturation interne chez le client

**Date** : 2026-10-26 · **Statut** : **acceptée** (décision de Vincent, 2026-10-26 : « en SaaS il faut facturer à
l'usage, mais en déploiement chez le client c'est au vCPU, mais il peut refacturer en interne ») · **Tranche** : la
décision 10.3 sur l'unité (`docs/strategie/positionnement.md` §6) · **Précise** : [ADR 0036](0036-fournisseur-de-paiement-manuel-par-defaut-stripe-en-option.md),
[ADR 0053](0053-metriques-d-usage-et-traces-opentelemetry.md), [ADR 0082](0082-deux-produits-open-source.md) (l'abonnement
éditeur) · **Livré** : #305, #325, #326, #331, #333 (2026-10-26).

## Contexte

graal hérite de l'ancien SaaS un moteur d'usage et de coût : à la fin d'un run, `EventManager.createInstanceUsage`
écrit des minutes d'instance (`s_billing.usage`) ; `CostManager` les valorise à une grille de prix
(`s_billing.price`, prix MENSUEL d'un type d'instance ÷ 43 200 minutes) ; `InvoiceManager` en tire une facture
mensuelle (PDF, Factur-X, PAdES, Stripe en option). L'offre annoncée, elle, est un **abonnement annuel au vCPU**
« sans facturation à l'usage » (site, page Tarifs ; positionnement §6). Les deux ne se recoupaient pas, et le moteur
avait des défauts qui rendaient ses montants faux (relevés le 2026-10-26 sur `main`) :

- la durée part du **lancement** (`run.created`) : file d'attente, tirage d'image et `Pending` sont comptés (×3
  pour 10 min d'attente et 5 min de calcul) ;
- un run **annulé** n'écrit aucun usage ;
- l'usage d'un run ne porte pas son **workflow** : `GET /costs?for=workflow` est vide ;
- un **endpoint** de serving n'est compté qu'à sa suppression ;
- `GET /costs` lève sur un usage `SUPPORT`.

En prod (graal.systems), au 2026-10-26 : **0 facture émise, 0 prix dans la grille**, 1 ligne d'usage. Changer le
calcul ne touche aucune facture existante.

## Décision

1. **Un seul moteur d'usage, juste dans les deux modes.** L'usage est écrit de la même façon partout. La durée
   facturable d'une charge va de son **démarrage effectif** (premier passage en exécution) à sa fin, annulation
   comprise ; une charge qui n'a jamais démarré ne compte pas. Les charges longues (espaces, endpoints, entrepôts et
   flux gérés) sont **clôturées par période**, au moins à chaque arrêt et à chaque changement de mois. L'usage porte
   ses dimensions de rattachement (projet, job, run, workflow, run de workflow, espace, endpoint).
2. **L'unité est l'ALLOUÉ, pas le consommé.** On compte ce qui est réservé sur le cluster (type d'instance × minutes,
   donc vCPU et mémoire alloués), comme un fournisseur de cloud. L'usage MESURÉ (ADR 0053 : CPU et mémoire
   réellement consommés) n'entre pas dans le montant ; il est affiché à côté, comme **taux d'utilisation**, pour
   repérer le gaspillage (« 8 vCPU réservés, 1,2 utilisés »).
3. **Le mode est un réglage de déploiement** : `graal.billing.mode` (`GRAAL_BILLING_MODE`, valeur `chart`
   `billing.mode`).
   - **`saas`** (graal.systems, opéré par l'éditeur) : **facturation à l'usage** de chaque locataire à la grille de
     l'éditeur. Factures mensuelles émises **automatiquement** (balayage du leader, le mois clos), en plus de
     `POST /invoices` ; paiement manuel par défaut, Stripe en option (ADR 0036). Les prix sont posés par
     l'administrateur de la plateforme (l'éditeur).
   - **`self-hosted`** (défaut du chart et de l'image ouverte) : le client paie à l'éditeur un **abonnement annuel au
     vCPU** (ADR 0082), facturé **hors du produit**. Le moteur sert à la **refacturation interne** : l'administrateur
     de la plateforme (le client) pose SA grille de prix internes, et les coûts par projet, job, workflow et espace
     se lisent et s'exportent comme aujourd'hui. Les écritures de factures de l'éditeur
     (`POST /invoices`, envoi, Stripe) répondent **501 `feature_disabled`** ; aucune facture n'est émise au nom de
     l'éditeur depuis une installation client.
4. **L'unité de l'abonnement est le vCPU du quota d'exécution** (le quota CPU du namespace des runs, `graal-run`
   par défaut) : plafonné, mesurable, vérifiable par le client. Une page d'administration montre les vCPU souscrits,
   le quota et le pic réellement alloué sur la période. Les paliers et les montants restent des hypothèses
   commerciales (positionnement §6).
5. **Ce qui n'est pas facturé tant que ce n'est pas mesuré** : le trafic sortant (`EGRESS`, F8.13) et le stockage
   (`LOGS`) n'ont pas de mesure ; aucun usage n'est inventé pour eux. Les runs sur un device edge ne sont pas
   facturés (matériel du client).

## Conséquences

- Un locataire SaaS voit avant la fin du mois ce qu'il paiera (coûts du mois en cours, même calcul que la facture) ;
  un client installé voit ce que chaque direction ou projet a consommé, à sa propre grille.
- Le défaut est `self-hosted` : une installation tirée de l'image ouverte n'émet jamais de facture au nom de
  l'éditeur, même si quelqu'un remplit la grille de prix.
- La numérotation des factures (dette 60 de `backend/CLAUDE.md`) doit être tranchée avant la première facture SaaS.
- Le site (page Tarifs, fr/en) et le positionnement §6 décrivent désormais les deux modèles : à l'usage en SaaS, au
  vCPU en installation, refacturation interne incluse. Les montants restent des hypothèses ; chaque fonction affichée
  garde sa ligne au registre (doctrine D4, ADR 0023).
- Le calcul change pour les usages futurs seulement ; les usages déjà écrits ne sont pas recalculés.

## Chantiers

| # | Chantier | Statut |
|---|---|---|
| 1 | Calcul juste : démarrage effectif, runs annulés, workflow, clôture par période, `SUPPORT` | **livré** (#325, 2026-10-26) : `run.started_at`, annulation facturée une fois, `workflow_id`/`workflow_run_id`, `UsagePeriodCloser` (clôture au 1er du mois), délais SMTP 10 s |
| 2 | `graal.billing.mode` (`saas` / `self-hosted`), 501 des écritures de factures en `self-hosted`, valeur du chart (`saas` en prod graal.systems) | **livré** (#331, 2026-10-26) : 13 opérations en 501 `billing.editor-invoicing`, liste dans `backend/CLAUDE.md` |
| 3 | Factures mensuelles automatiques en `saas` (leader, mois clos, idempotent) | **livré** (#331, 2026-10-26) : `MonthlyInvoiceIssuer`, le 1er à partir de 2 h UTC, index unique par locataire et par mois. **Coupé sur dev et prod** (`billing.invoices.autoEnabled: false`) jusqu'à la numérotation légale (dette 60) et la grille SaaS |
| 4 | Taux d'utilisation (mesuré ÷ alloué) dans les coûts et la console | **livré** (#333, 2026-10-26) : 7 champs additifs de `ProjectCost` (`GET /costs/projects`), rattachement charge par charge (run, espace, endpoint), colonne « Utilisation » de la console, `get_costs_by_project` du MCP — méthode et limites dans `backend/CLAUDE.md` |
| 5 | Page « Abonnement » (vCPU souscrits, quota, pic alloué) en `self-hosted` | **livré** (#333, 2026-10-26) : `GET /subscription-usage` (plateforme seule, 501 `billing.vcpu-subscription` en `saas`), `graal.billing.subscription.vcpu` (chart `billing.subscription.vcpu`), page `/$tenant/subscription` |
| 6 | Site (Tarifs fr/en), positionnement §6, registre (F8.12, F12.10) | **livré** (#326, 2026-10-26) : F12.14, F12.15, F12.16 ajoutées |
