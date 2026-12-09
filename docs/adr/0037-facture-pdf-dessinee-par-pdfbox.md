# ADR 0037 — La facture PDF est dessinée par Apache PDFBox

**Date** : 2026-10-10 · **Statut** : acceptée (lot L01) · **Portée** :
`backend/app/…/billing/domain/{InvoiceManager,InvoicePdfRenderer}`, `backend/app/pom.xml` ·
**Remplace** : la coupure de la génération (R3.1, 2026-09-30, 501 `billing.invoice-generation`)

## Contexte

La génération reposait sur iText 8 (AGPLv3), retiré le 2026-09-30 pour sa licence ; `POST /invoices`
répondait 501, le téléchargement d'une facture sans document aussi, et le courriel de facture partait
sans pièce jointe (dette 27). Elle ne marchait pas avant non plus (magasin `sign.jks` absent).

## Décision

1. **Apache PDFBox 3.0.8** (Apache-2.0, juillet 2026), pas OpenPDF. OpenPDF (LGPL-2.1 / MPL-2.0) aurait
   permis de garder un rendu HTML (Flying Saucer), mais l'ancien gabarit n'a jamais été relu en
   production, et PDFBox apporte en plus ce qu'il faut pour PROUVER le rendu : `PDFTextStripper`, qui
   relit le texte du PDF produit dans les tests. Une licence Apache-2.0, comme le reste du produit, et
   une bibliothèque de la fondation Apache maintenue. `commons-logging` est exclu (banni par
   l'enforcer ; `jcl-over-slf4j` le remplace).
2. **Une page A4 composée en Java** (`InvoicePdfRenderer`), police Metropolis embarquée (OFL, déjà
   livrée), page supplémentaire quand les lignes débordent ; un caractère absent de la police devient
   `?` au lieu de casser la facture. Contenu : émetteur (`graal.billing.us`), client (société de
   l'abonnement, à défaut son contact), numéro, dates d'émission et d'échéance, période, une ligne par
   produit tarifé, totaux HT, TVA, TTC, moyen de paiement, référence de paiement et coordonnées de
   virement, mentions de retard (art. L441-10 du Code de commerce).
3. **L'émission** (`POST /invoices?month=`, plateforme seule) tire le numéro de la séquence
   `s_billing.identifier` et écrit numéro, facture, lignes et PDF dans **une transaction** R2DBC : un
   échec ne consomme pas de numéro (séquence continue, CGI ann. II art. 242 nonies A). Une seconde
   facture du même mois pour le même locataire est refusée (400 `INVOICE_ALREADY_EXISTS`).
4. Une facture **sans document** (écrite avant ce lot) voit son PDF rendu au premier téléchargement,
   puis gardé : le 501 de la génération disparaît.

## Reste (non fait, explicitement)

- Le XML **Factur-X / ZUGFeRD** embarqué (l'ancien code passait par mustangproject) et la **signature**
  électronique du PDF : à faire avant la facturation électronique obligatoire entre entreprises
  (réforme française, calendrier 2026-2027) ; la signature exigera un certificat venu du coffre.
- La suppression d'une facture IMPAYÉE (`DELETE /invoices/{id}`, dette 60) reste possible et laisse
  un trou dans la séquence : à remplacer par une annulation (avoir) avant la facturation réelle en
  production — décision de produit, signalée dans le registre des écarts.
