# ADR 0006 — La console et l'API partagent un seul hôte

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `deploy/graal`

## Contexte

Le plan (§5) annonce `app.` pour « front, `/api`, `/mlflow` ». L'image de la
console le suppose déjà : `web/apps/console/docker/Dockerfile` pose
`GRAAL_API_URL=/api` par défaut, et sa CSP est
`connect-src 'self' ${GRAAL_CSP_CONNECT_SRC}`.

L'autre modèle — un hôte par service, comme ophélie (`app.` et `api.`) — est
possible mais a un coût : CORS à configurer et à maintenir côté backend, un
préflight `OPTIONS` sur chaque requête non simple, et `connect-src` à élargir
dans la CSP, ce qui affaiblit précisément la protection qu'elle apporte.

## Décision

**Un seul `VirtualServer`**, hôte `app.<hostPrefix><domain>`, trois routes dans
cet ordre :

| Chemin | Vers | Pourquoi |
|---|---|---|
| `/api` | `graal-api` | le contrat de l'image de la console |
| `/mlflow` | `graal-api` | la façade MLflow est un module du monolithe (loopback Feign), même processus |
| `/` | la console | SPA, attrape-tout — **en dernier**, sinon il capture tout |

`identity.` (Keycloak) reste un hôte à part : c'est une redirection de document
du navigateur, pas un appel `fetch`, donc `connect-src` n'a pas à le citer.

## Conséquences

- Aucune configuration CORS sur `graal-api`, et `connect-src 'self'` suffit.
- Le websocket de notifications et le suivi de logs en direct passent par le même
  upstream : `read-timeout`/`send-timeout` sont portés à 1 h sur l'upstream `api`
  (le défaut nginx de 60 s couperait une connexion silencieuse, et le symptôme
  côté console serait « les logs s'arrêtent », pas une erreur).
- L'upstream `api` **ne rejoue rien** (`next-upstream-tries: 1`) : il n'y a
  qu'une réplique, et rejouer un `POST /jobs/…/run` créerait deux runs.
- Si un jour la console doit vivre ailleurs (CDN, domaine client), il faudra
  ouvrir CORS et élargir la CSP **dans le même changement** : les deux ensemble,
  jamais l'un sans l'autre.

## Non vérifié

Le comportement websocket de l'`ingress-nginx` de NGINX Inc. à travers un
`VirtualServer` n'a pas été observé sur un cluster. Les champs `read-timeout` /
`send-timeout` existent bien dans la CRD (lu le 2026-09-24), mais que
l'`Upgrade` soit relayé reste à prouver au premier déploiement.
