# ADR 0098 — Numérotation des factures : `GS-<année>-<rang>`, une séquence par émetteur, avoirs compris

**Date** : 2026-10-27 · **Statut** : acceptée (décision D7 de Vincent, 2026-10-27) · **Portée** :
`backend/app/…/billing/{InvoiceNumber,adapter/IdentifierGeneratorRepositoryAdapter,jdbc/R2DbcIdentifierGeneratorRepositoryAdapterImpl,domain/InvoiceManager}`,
changelog `billing-updates-0.6-numerotation-annuelle` · **Précise** : [ADR 0038](0038-avoirs-factur-x-signature-sepa.md)
(avoirs dans la même séquence), [ADR 0089](0089-facturation-a-l-usage-en-saas-abonnement-au-vcpu-chez-le-client.md)
(factures mensuelles automatiques).

## Contexte

Jusqu'ici, factures et avoirs tiraient `GS<n>` d'un compteur unique (`s_billing.identifier`, ligne `invoice`),
par `UPDATE … RETURNING` dans la transaction de la facture : continu, sans doublon, mais sans année — un rang qui
grossit indéfiniment et ne dit pas quand le document a été émis. Vincent demande (D7) une séquence continue par
année civile, au format `GS-2026-0001`, et que l'on tranche le sort des avoirs.

### Ce que disent les textes (lus le 2026-10-27)

| Source | Ce qu'elle dit | Lu |
|---|---|---|
| CGI, ann. II, art. 242 nonies A, I-7° | « un numéro unique basé sur une séquence chronologique et continue » | **Non lu sur Légifrance** (pages introuvables ou 404 par l'outil de lecture) ; texte cité par le BOFiP §70 ci-dessous |
| [BOFiP BOI-TVA-DECLA-30-20-20-10-20131018](https://bofip.impots.gouv.fr/bofip/140-PGP.html), §70 | reprend le 7° : numéro unique, séquence chronologique et continue | oui, version en vigueur affichée : 18/10/2013 |
| idem, §80 | numérotation « par séries distinctes lorsque les conditions d'exercice de l'activité de l'assujetti le justifient » | oui |
| idem, §90 | chaque série : chronologique « au fur et à mesure de l'émission », continue, et « deux factures émises la même année ne puissent pas porter le même numéro » ; préfixe distinct conseillé par série | oui |
| idem, §100 | exemples de justification : plusieurs sites de facturation, plusieurs catégories de clients aux règles différentes, modes d'émission mixtes (autofacturation, électronique, papier) | oui |
| idem, §110 | des clients établis dans plusieurs États « ne justifie[nt] pas, en principe, à elle seule » une série **par client** ou par État | oui |
| idem | ne traite pas des avoirs | oui |
| CGI art. 289, I-5 | un document rectificatif qui fait référence à la facture initiale de manière précise et non équivoque est assimilé à une facture | **Non lu sur Légifrance** ; lu dans des commentaires ([ma-facture-electronique.org, avoir ou rectificative](https://ma-facture-electronique.org/types-de-facture/avoir-ou-rectificative/), [legalplace.fr](https://www.legalplace.fr/guides/facture-erronee/)), donc à confirmer |
| [ma-facture-electronique.org, numérotation](https://ma-facture-electronique.org/types-de-facture/numerotation-des-factures/) (mise à jour du 06/10/2026) | remise à zéro annuelle admise si l'année figure dans le numéro ; avoirs dans la séquence principale OU en série dédiée préfixée, sans fondement cité | oui (source secondaire) |

## Décision

1. **Format** `GS-<année>-<rang>`, rang sur quatre chiffres au moins (`GS-2026-0001` ; `GS-2026-10000` au-delà,
   jamais tronqué). L'année est celle de la **date d'émission imprimée**, en UTC comme toutes les dates de la
   facture (PDF, Factur-X). Le rang repart à 1 chaque 1er janvier : l'année dans le numéro suffit à ce que deux
   documents émis la même année n'aient jamais le même numéro (§90), et à ce qu'aucun numéro ne se répète d'une
   année sur l'autre.
2. **Avoirs dans la MÊME séquence** (`GS-2026-0043` annule `GS-2026-0042`), pas de série `AV-` :
   - un avoir est assimilé à une facture (art. 289, I-5) : il lui faut un numéro de **la** séquence
     chronologique et continue ; une séquence unique le satisfait sans condition ;
   - une série distincte doit être **justifiée par les conditions d'exercice de l'activité** (§80) et utilisée
     conformément à sa justification ; les exemples du §100 ne citent pas le type de document. Une série `AV-`
     serait probablement admise, mais elle reposerait sur une justification que le BOFiP ne donne pas : risque
     inutile ;
   - la nature du document reste lisible sans préfixe : titre « Avoir », mention « Annule la facture … »,
     `TypeCode` 381 du Factur-X (380 pour une facture), `kind = credit_note` dans l'API ;
   - c'est déjà la règle de l'ADR 0038 : la garder évite de changer de pratique en cours d'année.
3. **Une séquence par ÉMETTEUR, pas par locataire.** L'émetteur est l'exploitant de l'instance (l'éditeur en
   SaaS, l'opérateur chez un client auto-hébergé) ; les locataires sont ses clients. §110 : une série par client
   ne se justifie pas en principe. Une instance = une base = une séquence.
4. **Concurrence** : `SELECT … FOR UPDATE` sur la ligne `invoice` (l'ancien compteur, gelé, qui ne sert plus que
   de verrou), lecture de l'horloge SOUS ce verrou, puis `INSERT … ON CONFLICT DO UPDATE … RETURNING` sur
   `invoice:<année>` — dans la transaction qui écrit la facture, ses lignes, son PDF signé (et, pour un avoir,
   la facture annulée). Le verrou tient jusqu'au commit : deux émissions simultanées sont servies l'une après
   l'autre (aucun doublon), dans l'ordre de leurs dates (chronologique), et un rollback rend le rang (aucun trou).
   Écartés : `MAX()+1` (deux lecteurs lisent le même maximum) ; `SEQUENCE` PostgreSQL (`nextval` n'est pas
   rendu au rollback : trou). Coût assumé : les émissions de l'instance sont sérialisées pendant le rendu du PDF
   (quelques centaines de millisecondes) — une fois par locataire et par mois.
5. **Documents déjà émis : inchangés.** Un numéro émis est imprimé, signé (PAdES), envoyé et sert de référence de
   virement : il ne se réécrit pas. Pour que l'année de la migration reste continue, sa séquence **reprend le
   compteur d'avant** si des documents de cette année existent (sinon elle part de 0). Mesuré le 2026-10-27 en
   lecture seule : **dev** `GS1`…`GS10` (5 factures, 5 avoirs, tous 2026, compteur 10) → premier nouveau numéro
   `GS-2026-0011` ; **prod** aucune facture, compteur 0 → `GS-2026-0001`.

## Conséquences

- Contrat inchangé : `Invoice.id` est déjà une chaîne libre ; seule sa valeur change de forme.
- Un numéro `GS-AAAA-NNNN` tient dans les identifiants SEPA (`EndToEndId` = numéro + 8 caractères, 35 au plus,
  tiret permis) et dans les noms de fichier du PDF.
- Console, MCP, site et docs montrent le nouveau format ; les factures d'avant restent affichées telles quelles.
- Preuves : `InvoiceNumberSequenceOnPostgresTest` (PostgreSQL réel : 24 émissions simultanées → 0001…0024 dans
  l'ordre des dates ; rollback sous concurrence → pas de trou ; changement d'année ; migration dev et prod),
  `InvoiceGenerationTest` (numéro imprimé et dans le Factur-X), `BillingPaymentFlowContextTest` et
  `BillingCreditNoteSepaContextTest` (vrai contexte : format, avoir au rang suivant de la même année).
- **Non vérifié** : le texte de l'art. 242 nonies A et de l'art. 289 sur Légifrance (cité par le BOFiP et par
  des commentaires) ; l'avis d'un expert-comptable sur la reprise du compteur dans l'année de migration (choix
  conservateur : aucun trou, aucun numéro réécrit).

## Ce qui ferait changer d'avis

- Un avis de l'administration ou d'un expert-comptable exigeant une série distincte pour les avoirs : la série
  `AV-<année>-<rang>` se poserait sur le même mécanisme (une clé `credit-note:<année>` sous le même verrou), à partir
  du 1er janvier suivant — jamais en cours d'année.
- Plusieurs émetteurs dans une même instance (une instance SaaS qui facturerait pour le compte de plusieurs
  sociétés) : une séquence par émetteur, préfixe propre à chacun (BOFiP §130 pour le mandataire).
- Un volume d'émission qui rendrait la sérialisation coûteuse : tirer le numéro après le rendu du PDF n'est pas
  possible (il est imprimé et signé) ; il faudrait sortir la signature de la transaction.
