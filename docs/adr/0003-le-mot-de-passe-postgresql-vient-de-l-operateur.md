# ADR 0003 — Le mot de passe PostgreSQL vient de l'opérateur Zalando, jamais d'Infisical

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `deploy/graal`, `deploy/keycloak`, `backend/ENV.md`

## Contexte

`backend/ENV.md` range `POSTGRES_PASSWORD` dans Infisical `/app`, au même titre
que les 30 autres clés. C'est l'héritage du legacy, où la base était configurée à
la main.

Sur le paved road, la base est un CR `postgresql` de l'opérateur Zalando :
l'opérateur **génère** le mot de passe de chaque rôle et l'écrit dans un Secret
qu'il nomme lui-même, `<user>.<cluster>.credentials.postgresql.acid.zalan.do`. Il
peut le faire tourner. Deux sources de vérité pour le même secret, c'est une
rotation qui casse l'application sans que rien ne la relie à sa cause.

## Décision

Le mot de passe et le nom d'utilisateur viennent **du Secret généré par
l'opérateur**, par `secretKeyRef`, posés dans `env:` du conteneur (helper
`graal.postgresEnv`). `POSTGRES_PASSWORD` **ne doit pas exister** dans Infisical
`/app`. Même chose côté Keycloak (`KC_DB_USERNAME`, `KC_DB_PASSWORD`).

Le placement dans `env:` et non dans `envFrom:` n'est pas cosmétique : `env`
l'emporte sur `envFrom`. Si quelqu'un ajoutait quand même la clé dans Infisical,
c'est la valeur de l'opérateur qui gagnerait — le système reste correct, mais il
resterait deux vérités dont une ignorée en silence. D'où l'interdiction explicite.

## Conséquences

- Aucune copie du mot de passe de la base n'existe dans git ni dans Infisical.
- La rotation est possible sans toucher au coffre : l'opérateur réécrit le
  Secret, et l'annotation `secrets.infisical.com/auto-reload` ne suffit pas à
  redémarrer les pods (elle ne suit que les secrets Infisical). **Une rotation de
  mot de passe de base demande donc un redémarrage manuel** — c'est la
  contrepartie, elle est connue.
- **Action pour Vincent** : ne PAS créer `POSTGRES_PASSWORD` dans Infisical
  `graal` `/app`, contrairement à ce que laisse croire `backend/ENV.md`. Ce
  document doit être amendé par le worktree backend (hors de notre périmètre).
