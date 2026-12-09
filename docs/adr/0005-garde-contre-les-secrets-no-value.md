# ADR 0005 — Une garde de démarrage contre les secrets `<no value>`

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `deploy/graal`

## Contexte

L'opérateur Infisical **n'échoue pas** sur une clé absente du coffre. Il
matérialise la chaîne littérale `<no value>` dans le Secret, et l'`InfisicalSecret`
se déclare `ReadyToSync=True`.

Le résultat est le pire cas de diagnostic : un mot de passe littéralement faux,
un 401 côté Keycloak ou un `AccessDenied` côté S3, et **aucun indicateur rouge**
nulle part — ni dans le CR, ni dans le Secret, ni dans l'état de l'Application.
Le contrat `backend/ENV.md` compte ~31 clés ; il suffit qu'une seule manque.

## Décision

Un initContainer `preflight-secrets` dans le pod `graal-api`. Il lit
`graal-app-secrets` en `envFrom`, vérifie que chaque clé de
`api.requiredSecretKeys` est présente **et différente de `<no value>`**, et sort
en erreur en nommant les clés fautives — **jamais leurs valeurs**.

Il réutilise l'**image de l'API** : aucun pull supplémentaire, aucun projet Harbor
de plus, et `eclipse-temurin:25-jre` a un `/bin/sh` (socle Java 25 LTS, D5).

## Conséquences

- Une clé manquante donne un pod `Init:Error` et un message qui dit la clé, le
  projet, l'environnement et le dossier Infisical. Au lieu d'un 401 quelque part,
  plus tard.
- La liste est **volontairement courte** (7 clés, celles sans lesquelles rien ne
  peut fonctionner) et non les 31 : une garde qui échoue sur une clé optionnelle
  bloquerait un démarrage légitime, et on finirait par la désactiver.
- Désactivable par `api.preflight.enabled: false`, mais pas par défaut.
- Cette garde ne couvre **pas** Keycloak : ses clés sont substituées à l'import du
  realm, et Keycloak écrirait `<no value>` comme secret de client sans broncher.
  Angle mort connu, non traité ici.
