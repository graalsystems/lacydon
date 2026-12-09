# ADR 0036 — Le paiement passe par un port « fournisseur » : manuel par défaut, Stripe en option

**Date** : 2026-10-10 · **Statut** : acceptée (lot L01, demande de Vincent du 10/10 : une fonction qui
dépend d'un service externe facultatif a une implémentation par défaut qui marche sans lui) ·
**Portée** : `backend/app/…/billing/{adapter,domain,payment,api}`, contrat (`/stripe/*`,
`PATCH /transactions/{id}`), chart (`api.secretEnv`, `api.billing`) · **Remplace** : la décision de
garder `/stripe/*` en 501 (dette 60 de `backend/CLAUDE.md`, 2026-10-06)

## Contexte

Stripe a été retiré au C6 (`stripe-java` et `stripe-billing-repository`, commit `54488856`). Depuis :
`GET /stripe/public-key` et `POST /stripe/create-setup-intent` répondaient 501 par le repli du
contrat ; les deux ports `RemotePaymentMethodRepositoryAdapter` et `RemoteTransactionRepositoryAdapter`
répondaient 501 par `DisabledAdapters` ; un moyen de paiement SEPA, carte ou PayPal ne pouvait pas
être enregistré (il exigeait un identifiant Stripe) ; une transaction restait `scheduled` pour
toujours ; rien ne marquait une facture payée hors d'un webhook Stripe qui n'existait plus. Et
`POST /transactions` ne contrôlait aucun droit.

## Décision

### 1. Un port, deux adaptateurs

`PaymentProviderAdapter` (paquet `billing.adapter`) remplace les deux ports `Remote*` :
`configuration`, `createSetup`, `register` (vérifier et masquer un moyen de paiement AVANT de
l'écrire), `detach`, `charge`, `parseEvent`. `PaymentProviders` (domaine) choisit : **Stripe s'il est
configuré, sinon le fournisseur manuel**, pour les NOUVEAUX moyens de paiement ; un moyen déjà
enregistré reste chez le fournisseur qui l'a enregistré (`payment_method.provider`).

### 2. Le fournisseur MANUEL, toujours présent, sans service externe

- **Prélèvement SEPA déclaré.** `POST /stripe/create-setup-intent` tire une référence unique de mandat
  (RUM, `GRAAL-` + 16 caractères) enregistrée `pending` dans `s_billing.sepa_mandate` ; la console
  affiche le mandat (créancier, ICS, RUM) ; `POST /paymentmethods` (`sepa`, IBAN, titulaire,
  `remote_payment_method_id` = la RUM) le signe : IBAN vérifié (ISO 13616, modulo 97) puis **scellé**
  par le coffre du locataire (ADR 0015) — seul l'IBAN masqué entre dans le moyen de paiement —,
  horodatage, `X-Real-IP` et navigateur du signataire (la preuve du consentement). Une RUM ne se signe
  qu'une fois, et seulement par le locataire qui l'a tirée. Supprimer le moyen de paiement **révoque**
  le mandat (jamais effacé : c'est une pièce).
- **Virement.** Un moyen `in_person` : la transaction attend le virement, dont la référence est le
  numéro de facture, imprimé sur le PDF avec les coordonnées de l'opérateur (ADR 0037).
- Carte et PayPal exigent Stripe : 400 `PAYMENT_PROVIDER_UNSUPPORTED`.
- **Règlement à la main** : `PATCH /transactions/{id}` (addition de contrat, `updateTransaction`),
  administrateur de la plateforme seul, `replace /status` → `succeeded` | `failed`, seulement depuis
  `scheduled` | `pending` et hors Stripe (écriture conditionnelle : deux règlements concurrents n'en
  font qu'un). `succeeded` marque la facture `PAID` et envoie le courriel de facture, PDF joint.

### 3. Le fournisseur STRIPE, quand `GRAAL_STRIPE_SECRET_KEY` est posée

Client REST écrit sur le `WebClient` réactif, **pas `stripe-java`** : la bibliothèque pèse 20 Mo en
33.x (6,8 Mo en 20.x, retirée au C6 pour son poids), ne fait que du bloquant, et ne se configure (clé,
racine de l'API) que par des statiques du processus — un faux serveur de test y serait global à la JVM.
Graal n'utilise que six appels : recherche/création du client (métadonnée `tenant_id`), SetupIntent,
lecture et détachement d'un PaymentMethod, PaymentIntent confirmé hors session (clé d'idempotence =
la transaction). Version d'API épinglée (`Stripe-Version: 2024-06-20`). Un moyen `pm_…` doit
appartenir au client Stripe du locataire (sinon 400). Webhook `POST /stripe/webhook` (addition de
contrat, `stripeWebhook`, public) : signature `Stripe-Signature` vérifiée (HMAC-SHA256 de
`t.corps`, tolérance 300 s, comparaison à temps constant), `payment_intent.succeeded` /
`payment_failed` soldent la transaction trouvée DANS le locataire de la métadonnée. Sans Stripe :
501 `billing.stripe` — c'est la seule réponse 501 qui reste, et elle ne concerne pas le chemin par
défaut.

### 4. Contrat (additif, `NON_EMPTY`)

`PaymentProviderConfiguration`, `BankTransferCoordinates`, `PaymentSetup` (réponses de `/stripe/*`,
mêmes propriétés qu'avant plus `provider`…), `Transaction.payment_reference` (+ `payment_method_id`,
`initiator`, déjà émis), `SepaDetails.{holder_name, mandate_reference, mandate_signed_at}`,
`POST /invoices?month=YYYY-MM`. Les chemins gardent le nom `/stripe/*` hérité du legacy : les
renommer serait une rupture.

## Conséquences

- Plus aucun 501 de paiement sur le chemin par défaut ; `DisabledAdapters` n'a plus de bouchon de
  facturation.
- `POST /transactions` exige `/tenant/admin` (avant : tout jeton du locataire).
- La console sait déclarer un mandat SEPA et un virement. Le formulaire de carte Stripe (Stripe.js)
  n'est **pas** écrit : il demanderait d'ouvrir la CSP de la console à `js.stripe.com` — à faire le
  jour où un opérateur configure Stripe.
- Le serveur MCP gagne six outils de LECTURE de la facturation (`list_invoices`, `get_invoice`,
  `list_transactions`, `get_transaction`, `list_payment_methods` — IBAN re-masqué —,
  `get_payment_provider`) : 64 outils, aucun en écriture. Amende le compte de l'ADR 0033 (58), qui
  avait été fixé par Vincent : à valider par lui comme le précédent.
- Le prélèvement SEPA manuel est présenté par l'opérateur à sa banque (fichier SEPA hors graal) ;
  graal n'émet pas encore le fichier `pain.008`.

## Ce qui ferait changer d'avis

Un second prestataire (GoCardless, Mollie…) : il prendrait sa place derrière le même port.
