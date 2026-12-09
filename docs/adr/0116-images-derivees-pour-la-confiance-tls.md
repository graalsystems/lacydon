# ADR 0116 — Keycloak, l'outil d'administration de Polaris et Starburst passent en images dérivées pour la confiance TLS

**Date** : 2026-11-12 · **Statut** : acceptée (Vincent Devillers, « continue », 2026-11-12) · **Portée** :
`runtime-images/{keycloak,polaris-admin-tool,starburst}`, les déclencheurs de la CI,
les miroirs d'images de la CI, `.trivyignore.yaml` · **Prolonge** la « Précision du 2026-11-11 »
de l'[ADR 0087](0087-catalogue-iceberg-polaris-plutot-que-lakekeeper.md) (serveur Polaris)

## Contexte

CVE-2026-114820 et CVE-2026-114406 : les clés de huit intermédiaires eMudhra sont compromises ; toute JVM qui
fait confiance aux racines emSign accepte un certificat forgé (openjdk.org/emudhra). Le serveur Polaris est
corrigé depuis le 2026-11-11 (image dérivée, `graal-runtime/polaris`). Trois images de la plateforme portent
encore le défaut (mesuré le 2026-11-12) :

| Image | Où | JVM et magasin | Avant |
|---|---|---|---|
| `quay.io/keycloak/keycloak:26.7.4` (proxy `quay-proxy`) | `deploy/keycloak`, deux répliques en dev et prod | Red Hat OpenJDK 21.0.12.1, `/etc/pki/ca-trust/extracted/java/cacerts` | 146 entrées dont 4 emSign ; `ca-certificates` 2025.2.80 (CVE-2026-114406, CRITICAL) |
| `graal/polaris-admin-tool:1.8.0` (copie) | initContainer `bootstrap` de Polaris, dev et prod | Red Hat OpenJDK 21, même magasin | idem ; exception restreinte de `.trivyignore.yaml` (échéance 2026-12-07) |
| `starburst-proxy/…/starburst-enterprise:482-e.6` | moteur Starburst d'un locataire, dev seulement | Temurin 25.0.4.1 sous `/usr/lib/starburst/jvm` (trivy ne le voit pas) | 118 entrées dont 4 emSign |

Keycloak est le plus exposé : TLS SORTANT vers les fournisseurs d'identité externes des locataires et vers le
relais SMTP.

## Décision

1. **Une image dérivée par composant, qui ne change QUE la confiance TLS**, sur le modèle de
   `runtime-images/polaris` : même base au même digest, `ca-certificates` 2026.2.92 quand l'image a un
   gestionnaire de paquets (le paquet corrigé garde cinq ancres emSign), retrait par MOTIF des ancres
   eMudhra/emSign (liste de blocage Red Hat + `update-ca-trust`, ou `keytool -delete` pour un JRE posé à part),
   et une GARDE qui fait échouer le build s'il en reste une. Identité, commande, configuration inchangées.
2. **Keycloak** : l'amont est un ubi9-micro (ni microdnf, ni rpm, `trust` inutilisable faute de libp11-kit).
   Un étage de build sur un UBI 9.8 déjà dans Harbor (la copie `graal/polaris:1.8.0`) télécharge le paquet
   signé, l'installe dans une copie des fichiers de confiance de Keycloak (`rpm --root`, base rpm comprise :
   c'est ce que lit trivy), y applique la liste de blocage, et l'étage final ne reçoit que ces fichiers.
   Aucun `kc.sh build` n'est ajouté : le chart lance `kc.sh start` sans `--optimized`, comme avant.
3. **L'outil d'administration de Polaris** : le Dockerfile de `runtime-images/polaris`, à la base près ;
   `polaris-admin-tool.env` pointe désormais ce Dockerfile (`VALUES`), comme `polaris.env`.
4. **Starburst** : Dockerfile et preuve locale seulement, **sans Trigger** (ligne écrite dans
   les contrôles de la CI) : SEP est propriétaire, et la chaîne des images
   dérivées publie dans `graal-runtime`, projet PUBLIC (redistribution) ; graal-api ne tire une image Starburst
   avec un Secret que sous `starburst-proxy/`, avec le seul robot `graal-starburst-puller`.

## Conséquences

- Deux Triggers (`graal-runtime-keycloak-trigger`, `graal-runtime-polaris-admin-tool-trigger`) arrivent dans le
  même commit que leurs Dockerfiles : ils n'existent pas encore sur le cluster au push de la fusion, c'est le
  commit SUIVANT touchant chaque dossier qui lance le premier build (mesuré avec Polaris, #812).
- **Keycloak 26.7.4 a QUATRE autres CRITICAL** (jars Java, sans rapport avec eMudhra : netty-handler
  CVE-2026-75595, bcprov ×2 CVE-2026-8763, freemarker CVE-2026-84939 ; Trivy 0.75.0, 2026-11-12). Le scan
  bloquant de la CI rougira sur l'image dérivée tant qu'elle part de 26.7.4. Keycloak **26.7.5** les corrige :
  la même image dérivée, `BASE` à 26.7.5, est à 0 CRITICAL (preuve locale complète). Choisir la version est
  une décision de Vincent (montée de version de Keycloak en dev puis prod, et `dev/compose.yaml`).
- L'exception CVE-2026-114406 de `.trivyignore.yaml` RESTE, restreinte au paquet : elle couvre désormais les
  seules COPIES `graal/polaris:1.8.0` et `graal/polaris-admin-tool:1.8.0`, que le pipeline de copie scanne
  à chaque changement de leur `.env` et qui ne sont plus tirées par aucun chart une fois les images dérivées
  épinglées. Elle tombe avec la condition de retour ci-dessous.
- La copie `graal/polaris:1.8.0` sert aussi d'outil de build à Keycloak : changer de version de Polaris
  demande de reporter le digest dans le `BUILDER` de `runtime-images/keycloak/Dockerfile` (aucun contrôle
  ne le rappelle).

## Ce qui ferait changer d'avis

Pour chaque composant, une version amont dont le magasin ne porte plus aucune ancre eMudhra (la garde le dit)
et, pour les bases UBI, `ca-certificates` ≥ 2026.2.92 : supprimer le dossier et son Trigger, repointer
l'épinglage. Keycloak 26.8.2 n'y est pas (ca-certificates corrigé, mais 1 ancre emSign restante, mesuré le
2026-11-12).

## Pas encore fait

Les premiers builds en CI, puis le repointage des épinglages (orchestrateur : `keycloakx.image` de
`deploy/keycloak/values.yaml`, `polaris.adminToolImage` de `deploy/graal/values.yaml`), la sync de prod
(Vincent), et toute publication de l'image Starburst.
