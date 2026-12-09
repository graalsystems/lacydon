# ADR 0030 — Chaîne d'approvisionnement : SBOM, scan bloquant, signature, images par digest

**Date** : 2026-10-02 · **Statut** : acceptée · **Portée** : la configuration de la CI (task
`graal-supply-chain`, les quatre pipelines, `secrets/cosign.yaml`), `.trivyignore.yaml`,
les contrôles de la CI, `deploy/graal` · **Répond à** : revue du 2026-09-28, §2.4.3, §2.4.4, R3.2

## Contexte

La revue du 2026-09-28 relevait : images épinglées par **tag**, ni SBOM ni signature, Trivy
**informatif** (`trivy-fetch-report` du catalogue finit par `exit 0`). Le catalogue de la
plateforme ne fournit rien de plus : aucune occurrence de cosign, syft, sbom ni sigstore dans
`infra` (origin/main 241449c, 2026-10-02), aucune règle Kyverno `verifyImages`, aucune clé de
signature, aucun Fulcio. Et un tag Harbor se réécrit : le 2026-10-02, `graal-console:eadd7aeb`
et `graal-site:eadd7aeb` ne désignaient plus les digests notés dans les values le jour de
l'épinglage.

## Décision

1. **Une task propre, `graal-supply-chain`**, après `push-registry`, sur le **digest** :
   syft (CycloneDX) → oras (SBOM en referrer OCI) → Trivy (verdict CRITICAL) → cosign.
   Les quatre outils sont tirés par les proxys Harbor et **épinglés par digest**.
2. **Trivy scanne l'image, pas le SBOM.** Mesuré sur le prototype : `trivy sbom` sur le SBOM
   de syft ne voit pas les paquets Debian (graal-runtime/python : 0 CRITICAL contre 5 par
   `trivy image`). Le SBOM est publié ; le verdict vient de l'image.
3. **Bloquant sur CRITICAL, exceptions datées.** `.trivyignore.yaml` (format natif) : chaque
   entrée a sa date d'ajout, son auteur, sa raison et un `expired_at` à 90 jours au plus ;
   Trivy cesse de l'appliquer à l'échéance. `check_trivyignore.py` (couche 5 de `check-ci.sh`)
   refuse le reste, y compris une entrée expirée. Ne sont exceptées que les vulnérabilités
   qu'un rebuild ne corrige pas, plus deux exceptions courtes (14 jours) quand le correctif
   appartient à un autre propriétaire : freemarker de graal-api (`backend/`), la base
   distroless de graal-mcp (`web/`).
4. **Signature par clé, sans transparence publique.** Clé cosign dans le coffre
   (`graal` / `prod` / `/ci`), matérialisée par un InfisicalSecret. Pas de keyless (aucun
   Fulcio ne fait confiance à l'émetteur OIDC de la CI) ; pas de Rekor public (une
   signature d'image privée n'a pas à y figurer) — cosign v3 reçoit une signing-config
   vide. `SIGN_REQUIRED="false"` tant que la clé n'est pas posée : le run le dit
   (`SIGNED=false`), il ne le tait pas.
5. **Le chart tire par digest.** `graal.image` exige `image.digest` et rend
   `repo:tag@sha256:…`. `check-rendered.py` refuse une image `graal/` ou `graal-runtime/`
   sans digest. Kyverno `only-harbor-images` accepte cette forme (dry-run serveur sur dev).

## Conséquences

- **Kaniko pousse avant le scan** : une image rouge existe dans Harbor, non signée. La porte
  est la signature, et le refus au *pull* d'une image non signée est une règle Kyverno
  `verifyImages` côté plateforme — à demander, pas à écrire ici.
- **Les images de runtime référencées par `api.runtimeImages`** restent par tag : le
  scheduler y ajoute `-gpu` en suffixe (`RuntimeImageResolver.resolve`), ce qu'un digest
  casserait. Chantier backend.
- La signature n'a pas tourné sur Harbor : elle attend la clé (action de Vincent). Elle est
  prouvée contre un registre local (sign, attest, verify, refus d'une autre clé).

## Ce qui ferait changer d'avis

- armer la signature : poser la clé, commiter `deploy/cosign.pub`, `SIGN_REQUIRED: "true"`
  dans les quatre pipelines ;
- durcir : `BLOCKING_SEVERITY: "CRITICAL,HIGH"` dans la task.
