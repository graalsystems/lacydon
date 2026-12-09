#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Les deux verrous du poste partagé (règle du 2026-10-04), en une commande.
#
#   dev/verrou.sh lourd         <durée> -- <commande…>   # verify Maven, docker build (la mémoire)
#   dev/verrou.sh pile-a        <durée> -- <commande…>   # ce qui lit ou modifie la pile A ou k3d
#   dev/verrou.sh lourd+pile-a  <durée> -- <commande…>   # rebuild d'image PUIS k3d : les deux
#
#   <durée> : celle de `timeout` (`90m`, `600`…), ATTENTE DU VERROU COMPRISE ; au-delà, SIGTERM puis
#   SIGKILL 60 s plus tard. Aucune attente n'est infinie.
#
# Pourquoi. Un verify de c6 a tenu `/tmp/graal-pile-a.lock` 4 h, bloqué par une course de Spring
# Boot à l'arrêt : tout le reste attendait un verrou qui ne protégeait plus rien. D'où DEUX verrous
# (la mémoire d'un côté, l'état de la pile A et de k3d de l'autre) et une durée TOUJOURS bornée.
#
#   /tmp/graal-verrous/lourd.lock   : `mvnw verify`, `docker build` (dev/k3d/platform/build-images.sh,
#                                     dev/api-image.sh --build).
#   /tmp/graal-verrous/pile-a.lock  : seed, `test:live`, dev/k3d/platform/up.sh,
#                                     dev/k3d/platform/checks/deux-repliques.sh, smoke --k3d.
#
# Un DOSSIER 0777 SANS bit sticky, pas /tmp directement (2026-11-06). Deux comptes partagent ce poste ;
# dans /tmp (sticky), Linux refuse d'ouvrir en O_CREAT le fichier d'un AUTRE compte (fs.protected_regular=2) :
# `flock: cannot open lock file /tmp/graal-lourd.lock: Permission denied`, et les deux comptes ne se
# coordonnaient plus du tout. Hors d'un dossier sticky, la règle ne s'applique pas : chacun ouvre le verrou
# de l'autre en lecture, ce qui suffit à flock.
#   dev/verrou.sh fichier lourd|pile-a   # le chemin du verrou (dossier créé au besoin), pour un script qui
#                                        # appelle flock lui-même
#
# Ordre FIXE quand il faut les deux : lourd, puis pile-a — jamais l'inverse (interblocage).
# Forme : `timeout --kill-after=60 <durée> flock -x -o <verrou> …`.
#   - le timeout ENGLOBE l'attente : un verrou tenu par un orphelin ne bloque plus sans fin (le
#     2026-10-04, un job a tenu `lourd` 8 h en attendant `pile-a`, gardé par deux port-forwards
#     orphelins qui avaient hérité du descripteur) ;
#   - `-o` ferme le descripteur du verrou AVANT l'exec : la commande et ses enfants, même lancés en
#     arrière-plan, ne le gardent jamais. Seul le processus flock le tient, et il meurt avec elle.
# Les verrous tenus sont exportés (GRAAL_VERROU_LOURD=1, GRAAL_VERROU_PILE_A=1) : les scripts de
# dev/ s'en servent pour AVERTIR quand on les lance sans (ils ne reprennent jamais le verrou
# eux-mêmes : un enfant qui reprend le verrou de son parent l'attendrait pour toujours).
set -euo pipefail

DOSSIER=/tmp/graal-verrous
# Surchargeables pour les TESTS du lanceur seulement (des fichiers jetables) ; jamais en usage normal.
LOURD=${GRAAL_VERROU_LOURD_FICHIER:-$DOSSIER/lourd.lock}
PILE_A=${GRAAL_VERROU_PILE_A_FICHIER:-$DOSSIER/pile-a.lock}

usage() { printf 'usage : %s lourd|pile-a|lourd+pile-a <durée> -- <commande…> | fichier lourd|pile-a\n' "$0" >&2; exit 2; }

# Le dossier partagé : 0777 et SANS sticky (mkdir -m ignore l'umask). Un dossier sticky ramènerait le refus.
dossier() {
  case "$LOURD$PILE_A" in "$DOSSIER"/*) ;; *) return 0 ;; esac
  [ -d "$DOSSIER" ] || mkdir -m 0777 "$DOSSIER" 2>/dev/null || [ -d "$DOSSIER" ] \
    || { printf 'verrou : impossible de créer %s\n' "$DOSSIER" >&2; exit 2; }
  if [ -k "$DOSSIER" ] || [ "$(stat -c %a "$DOSSIER")" != 777 ]; then
    printf 'verrou : %s doit être en 0777 sans bit sticky (vu : %s, propriétaire %s) — sinon un autre compte ne peut pas ouvrir le verrou\n' \
      "$DOSSIER" "$(stat -c %A "$DOSSIER")" "$(stat -c %U "$DOSSIER")" >&2
    exit 2
  fi
}

if [ "${1:-}" = fichier ]; then
  dossier
  case "${2:-}" in lourd) printf '%s\n' "$LOURD" ;; pile-a) printf '%s\n' "$PILE_A" ;; *) usage ;; esac
  exit 0
fi
[ $# -ge 4 ] || usage
quoi=$1 duree=$2
[ "$3" = "--" ] || usage
shift 3
dossier

case "$quoi" in
  lourd)
    exec env GRAAL_VERROU_LOURD=1 timeout --kill-after=60 "$duree" flock -x -o "$LOURD" "$@" ;;
  pile-a)
    exec env GRAAL_VERROU_PILE_A=1 timeout --kill-after=60 "$duree" flock -x -o "$PILE_A" "$@" ;;
  lourd+pile-a)
    # Le second verrou est pris SOUS le premier ; une seule durée borne l'ensemble, attentes comprises.
    exec env GRAAL_VERROU_LOURD=1 GRAAL_VERROU_PILE_A=1 \
      timeout --kill-after=60 "$duree" flock -x -o "$LOURD" flock -x -o "$PILE_A" "$@" ;;
  *) usage ;;
esac
