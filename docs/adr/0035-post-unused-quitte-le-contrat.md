# ADR 0035 — `POST /unused` (`weird`) quitte le contrat

**Date** : 2026-10-10 · **Statut** : acceptée (lot L01 du programme « graal complet », demande de
Vincent du 10/10 : « plus de trous fonctionnels ou de 501 ») · **Portée** :
`backend/protocol/src/main/resources/{merged.yaml,notification-v100.yaml}` · **Déroge à** : la règle 1
de `CLAUDE.md` et de `backend/CLAUDE.md` (« toute évolution du contrat est additive »), pour cette
seule opération.

## Contexte

`POST /unused`, `operationId: weird`, tag `message`, « Send an message », est une opération du
contrat qu'aucun service n'a jamais servie. Lue dans le legacy (`team`, lecture seule, le 2026-10-06 ;
introduite par `1d16641aa` le 2024-06-28) : dans `notification-v100.yaml`, c'était la SEULE référence
active au schéma `Message` — la vraie route des messages y est commentée — et elle n'existait que pour
que le générateur de code de l'époque émette le modèle `Message`. Ce générateur n'existe plus
(`clients/` supprimé au C6, aucun générateur dans `protocol/`).

Depuis le C7 elle répondait 501 `feature_disabled` par le repli du contrat (`ContractFallbackRouting`),
avec son motif dans `backend/CLAUDE.md` (« Opérations du repli 501 tranchées »). C'est une réponse
honnête pour une fonction éteinte ; pour un chemin factice, c'est un mensonge : il dit « ça existe et
c'est éteint » d'une chose qui n'a jamais été une fonction. Le client généré (`@graal/api`) en tire un
hook `useWeird` qu'aucun écran ne peut utiliser.

## Décision

1. L'opération est **retirée** de `merged.yaml` et de `notification-v100.yaml`. Le chemin `/unused`
   répond désormais comme tout chemin inconnu (404) : ce n'est plus une opération du contrat.
2. Le schéma `Message` **reste** dans les composants : c'est un ajout de schéma, pas une opération, et
   le retirer ne gagnerait rien (règle « le contrat ne fait que grandir » pour tout le reste).
3. `operations-sans-routeur.txt` perd la ligne `POST /unused weird` ; `ContractStabilityTest` compte
   les opérations après le lot L01 (365 : −1 pour celle-ci, +2 pour `stripeWebhook` et
   `updateTransaction`).
4. **C'est la seule exception.** La règle additive reste entière : aucune autre opération ne quitte le
   contrat sans une ADR qui en montre, comme ici, qu'elle n'a jamais eu de fonction ni d'appelant.

## Vérifications

- Aucun appelant : `git grep -n "weird\|/unused"` hors `protocol/` ne trouve que l'inventaire du repli
  et la ligne de `backend/CLAUDE.md` (mises à jour), et `web/` ne l'appelle pas (le client généré se
  régénère sans `useWeird`).
- `ContractStabilityTest`, `OpenApiContractCoverageTest`, `WritesRequireAPermissionTest` verts au
  `verify` du lot (preuve : PR du lot L01).

## Ce qui ferait changer d'avis

Un client externe qui appellerait `POST /unused` : il n'en existe aucun connu (l'opération n'a jamais
rendu autre chose que 404 puis 501).
