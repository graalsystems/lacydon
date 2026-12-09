# ADR 0007 — Un catalogue de schémas CRD commité pour kubeconform

**Date** : 2026-09-24 · **Statut** : acceptée · **Portée** : `deploy/`

## Contexte

`helm template | kubeconform -strict` est le contrôle annoncé par `CLAUDE.md`.
Mais kubeconform ne connaît que les types du schéma Kubernetes amont. Nos charts
rendent trois **CRD** : `VirtualServer` (k8s.nginx.org), `InfisicalSecret`
(secrets.infisical.com) et `postgresql` (acid.zalan.do).

Sans catalogue, deux comportements, aucun utile :

- tel quel : `could not find schema for VirtualServer`, compté en `Errors` ;
- avec `-ignore-missing-schemas` : l'objet est **sauté**, et le résumé affiche
  `Invalid: 0` — on croit avoir vérifié.

Mesuré le 2026-09-24 : un `VirtualServer` portant `hosttypo:` au lieu de `host:`
passait le contrôle. C'est le piège que l'équipe infra venait de payer sur
ArgoCD, Cilium et Kyverno.

## Décision

Les schémas des trois CRD sont **générés depuis le cluster** (lecture seule) par
`deploy/gen-crd-schemas.py` et **commités** dans `deploy/schemas/`, à la
disposition du catalogue `datreeio/CRDs-catalog` :
`<group>/<kind en minuscules>_<version>.json`.

Le générateur fait deux traductions, sans quoi le catalogue ne servirait à rien :

1. `x-kubernetes-preserve-unknown-fields: true` devient
   `additionalProperties: true` — c'est le seul endroit où la CRD dit « ici tout
   est permis », et le jeter fermerait un champ libre ;
2. tout autre objet qui déclare des `properties` est **fermé**
   (`additionalProperties: false`). C'est ce qui donne son sens à `-strict` :
   kubeconform n'injecte pas cette fermeture pour un catalogue local, il compte
   sur des schémas déjà stricts (le registre par défaut a des fichiers
   `-strict.json` séparés).

`deploy/check-charts.sh` échoue aussi si `Skipped` est non nul : un type non
vérifié est un angle mort, pas un succès.

## Conséquences

- Le contrôle tourne **sans cluster et sans réseau**, et donne le même verdict
  demain. C'est la raison de commiter plutôt que de pointer vers GitHub.
- Il a immédiatement attrapé un vrai défaut : la CRD `postgresql` type ses
  `resources` en `string`, donc `cpu: 2` non quoté est refusé par l'apiserver
  alors que `cpu: 500m` passe. L'écart ne se serait vu qu'en prod.
- Les schémas se périment quand un opérateur monte de version. Régénérer :
  `deploy/gen-crd-schemas.py --context dev`. Le risque résiduel est un schéma
  plus vieux que le cluster — un faux négatif, jamais un faux positif.
- Les schémas viennent du cluster **dev**. Si prod portait une version différente
  d'un opérateur, le contrôle validerait contre le mauvais schéma. À revoir au J7.
