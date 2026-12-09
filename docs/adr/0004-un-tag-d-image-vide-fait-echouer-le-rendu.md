# ADR 0004 — Un tag d'image vide fait échouer le rendu

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `deploy/graal`

## Contexte

Aucune image de graal n'est encore construite : la CI du locataire n'est pas
armée. Les charts doivent pourtant être prêts, relus et vérifiés.

Le chart d'ophélie laisse `tag: ""` dans `values.yaml` et l'ensemence dans
`values-dev.yaml` — parce qu'Argo CD Image Updater y écrit un `parameter
override` qui fait autorité. graal n'a pas d'Image Updater (P6) : un `tag: ""`
resterait vide.

Trois issues possibles pour un tag vide :

| Issue | Ce qu'on voit |
|---|---|
| `image: …/graal-api:` | refus à l'apply, message d'apiserver cryptique |
| `image: …/graal-api` (sans tag) | Kubernetes résout `:latest` — ce qui tourne devient indéterminable |
| échec au **rendu** | message écrit par nous, avant qu'ArgoCD ne touche quoi que ce soit |

## Décision

Le helper `graal.image` passe le tag par `required`, avec un message qui dit quoi
faire : *« c'est le SHA du commit construit par Tekton (namespace la CI).
Le coller dans values-<env>.yaml »*.

## Conséquences

- Tant que les tags sont vides, l'Application `graal-app-dev` est en erreur de
  **rendu**, visible dans ArgoCD avec ce message. C'est l'état correct : dev ne
  peut pas monter sans image, et il vaut mieux le dire que le laisser deviner.
- `deploy/check-charts.sh` pose un faux tag (`--set-string`, quarante zéros)
  pour pouvoir vérifier les charts sans image. Ces `--set` disparaîtront le jour
  où `values-dev.yaml` portera de vrais SHA.
- `helm lint` **sans** ces `--set` échoue sur une erreur de syntaxe YAML
  trompeuse : le `required` coupe le rendu au milieu d'un document. C'est le
  comportement voulu, pas un défaut du chart — d'où le commentaire dans le script.
