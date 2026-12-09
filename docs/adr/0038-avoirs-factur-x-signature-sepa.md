# ADR 0038 — Avoirs, Factur-X signé, prélèvements SEPA : la facturation sans trou

**Date** : 2026-10-11 · **Statut** : acceptée (lot L01, vague 2 : « plus aucun trou fonctionnel ») ·
**Portée** : `backend/app/…/billing/{domain,jdbc,payment,api}`, contrat (`cancelInvoice`,
`createSepaDirectDebits`, `Invoice.kind`), chart (`api.billing.issuerSiren/issuerEmail`, secrets de
signature), console et MCP · **Complète** : les ADR [0036](0036-fournisseur-de-paiement-manuel-par-defaut-stripe-en-option.md)
et [0037](0037-facture-pdf-dessinee-par-pdfbox.md), dont il ferme la section « Reste »

## Contexte

Après #76/#77, quatre trous restaient écrits : la suppression d'une facture impayée laissait un trou de
numérotation ; le PDF n'embarquait ni le XML Factur-X ni signature ; le prélèvement SEPA déclaré devait
être présenté par l'opérateur sans que graal lui donne le fichier ; la carte Stripe n'avait pas de
formulaire.

## Décision

### 1. Une facture émise ne se supprime plus : elle s'annule par un avoir

`DELETE /invoices/{id}` rend **400 `INVOICE_ISSUED`** pour toute facture (payée : `INVOICE_ALREADY_PAID`,
inchangé). `POST /invoices/{id}/credit-notes` (addition, `cancelInvoice`, plateforme seule) émet un
**avoir numéroté dans la même séquence** (`GS<n>`, aucun trou), lignes en négatif, PDF « AVOIR … annule la
facture … », XML Factur-X de type **381** référençant la facture (BT-25, BT-26). La facture passe
`CANCELLED` et porte `credit_note_id` ; ses transactions ouvertes sont annulées. Une facture payée s'annule
aussi : l'avoir est `REFUND_DUE` (le remboursement se fait hors graal). Le mois annulé peut être réémis.
Numéro, avoir, lignes, PDF et changements d'état : une transaction. Colonnes `invoice.kind`,
`credited_invoice_id`, `credit_note_id` (migration additive `billing-updates-0.4`).

### 2. Factur-X EN 16931 dans un PDF/A-3b, signé PAdES

- **XML CII EN 16931 écrit à la main** (`FacturXWriter`) plutôt qu'avec la bibliothèque Mustang : elle tire
  Apache FOP, Jackson 2 et les bibliothèques ph-* (plusieurs dizaines de Mo) pour une facture qui n'a
  qu'une TVA et quelques lignes. Mentions obligatoires (frais de recouvrement, pénalités, escompte : codes
  PMT, PMD, AAB), SIREN (BT-30) et adresses électroniques (BT-34, BT-49) pour les règles françaises.
- **PDF/A-3b** (`PdfA3`) : profil de sortie sRGB du JDK, XMP (identification PDF/A, Dublin Core, schéma
  d'extension `fx`), XML en fichier associé `factur-x.xml` (`/AFRelationship /Alternative`).
- **Validé dans les tests** par le validateur open source Mustang 2.26.0 (Apache-2.0 ; veraPDF pour
  PDF/A, XSD et Schematron EN 16931, règles françaises BR-FR), en dépendance de **test** seulement :
  PDF/A-3b conforme, XML EN 16931 valide, aucun message BR-FR (`InvoiceGenerationTest`, rapports gardés
  sous `app/target/facturx/`).
- **Signature PAdES baseline B** (`InvoiceSigner`, PDFBox + BouncyCastle déjà présents) : CMS détachée,
  `ETSI.CAdES.detached`, `signing-certificate-v2`, sans `signing-time`, ajoutée en mise à jour
  incrémentale (le PDF/A-3 et son XML restent couverts et intacts). Clé : un PKCS#12 fourni par l'opérateur
  (`BILLING_SIGNING_KEYSTORE` du coffre) ; à défaut, **générée par graal** au premier usage (RSA 3072,
  certificat auto-signé de 10 ans au nom de l'émetteur) et gardée dans `s_billing.signing_key`, clé privée
  **scellée** (ADR 0015). Elle prouve l'intégrité et l'origine, pas une identité qualifiée.

### 3. Le fichier de prélèvement `pain.008.001.08`

`POST /sepa/direct-debits?collection_date=` (addition, `createSepaDirectDebits`, plateforme seule) : les
factures impayées dont le paiement attend un prélèvement sous mandat déclaré, **tous locataires**, en un
fichier ISO 20022 **validé contre le XSD officiel** (téléchargé d'iso20022.org, ressource de test). Chaque
transaction est marquée présentée (`pending` → `commited`) AVANT l'écriture du fichier (deux fichiers ne
portent jamais la même facture) ; FRST à la première présentation d'un mandat, RCUR ensuite ; IBAN du
débiteur descellé pour le seul fichier ; 204 si rien n'est dû ; 400 `SEPA_CREDITOR_NOT_CONFIGURED` sans
raison sociale, IBAN et ICS de l'opérateur. Le règlement reste à la main (`PATCH /transactions/{id}`,
désormais aussi depuis `commited`), une fois le relevé lu.

### 4. Le formulaire de carte Stripe

Quand le fournisseur actif est Stripe et qu'une clé publiable est configurée, la console charge Stripe.js
(`https://js.stripe.com/v3`, le seul chargement autorisé par Stripe pour rester hors du périmètre PCI),
monte l'élément de carte (une iframe de Stripe : le numéro ne passe jamais par graal) et confirme le
SetupIntent préparé par `POST /stripe/create-setup-intent` ; graal n'enregistre que l'identifiant `pm_…`,
relu chez Stripe (quatre derniers chiffres, échéance). La CSP de la console ne s'ouvre à Stripe que si
l'opérateur a posé `api.billing.stripePublicKey` dans le chart, et au strict minimum documenté par Stripe :
`script-src https://js.stripe.com`, `connect-src https://api.stripe.com`, `frame-src https://js.stripe.com
https://hooks.stripe.com` (cette dernière pour l'authentification forte 3-D Secure). Sans clé, la CSP est
inchangée et la console dit la carte indisponible, sans faux formulaire.

## Conséquences

- Plus de suppression de pièce comptable ; la séquence reste continue.
- Le validateur Factur-X alourdit le classpath de TEST (veraPDF, Saxon), pas l'image.
- La signature par défaut n'est pas qualifiée (eIDAS) : un opérateur qui en a besoin pose son PKCS#12.

## Reste

Le dépôt sur une plateforme de dématérialisation partenaire (PDP, réforme française 2026-2027) n'est pas
fait : graal produit des Factur-X conformes, il ne les transmet pas.
