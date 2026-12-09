#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# vim:sw=2:ts=2:sts=2:et
#
# Préparation du démarrage de la console. Ce script corrige DEUX défauts de l'image amont
# (`nginxinc/nginx-unprivileged:1.29-alpine`) constatés en montant la plateforme sur k3d.
#
# 1. `20-envsubst-on-templates.sh` **ne crée pas** son répertoire de sortie. Sur un chemin qui
#    n'existe pas, son `[ -w "$output_dir" ]` est faux : il journalise
#    « ERROR: … is not writable » puis **sort en succès** (`return 0`). Aucun template n'est
#    rendu, donc aucun bloc `server`, donc rien n'écoute sur 8080 et le pod part en CrashLoop
#    avec des sondes en « connection refused ». Le `mkdir -p` ci-dessous suffit à le réparer,
#    et il doit tourner AVANT le 20 (d'où le préfixe 05).
#
# 2. `30-tune-worker-processes.sh` (NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE) fait un
#    `sed -i` sur /etc/nginx/nginx.conf. Il ne peut pas marcher ici : le rootfs est en lecture
#    seule (et notre `COPY` rendait en plus le fichier root:root alors que l'on tourne en 101).
#    Il échoue en silence, `worker_processes auto` reste, et on mesure **24 workers pour une
#    limite de 200 m de CPU** — un worker par cœur du nœud, puis l'OOMKill. On calcule donc le
#    nombre de workers ici, depuis le quota CPU du cgroup, et on l'écrit dans un fichier de
#    /tmp inclus par nginx.conf : aucune écriture dans /etc, compatible `--read-only`.
set -eu

ME=$(basename "$0")
OUTPUT_DIR="${NGINX_ENVSUBST_OUTPUT_DIR:-/etc/nginx/conf.d}"

log() {
  [ -n "${NGINX_ENTRYPOINT_QUIET_LOGS:-}" ] || echo "$ME: $*"
}

# --- défaut 1 : le répertoire de sortie d'envsubst -------------------------------------------
mkdir -p "$OUTPUT_DIR"
if [ ! -w "$OUTPUT_DIR" ]; then
  echo >&2 "$ME: erreur fatale : $OUTPUT_DIR n'est pas inscriptible ; nginx n'aurait aucun bloc server."
  exit 1
fi
log "répertoire de sortie prêt : $OUTPUT_DIR"

# --- défaut 2 : worker_processes déduit du quota CPU -----------------------------------------
ceildiv() { echo $(( ($1 + $2 - 1) / $2 )); }

# cgroup v2 : « <quota> <period> », ou « max <period> » quand aucune limite n'est posée.
quota_v2() {
  [ -r /sys/fs/cgroup/cpu.max ] || return 1
  read -r quota period < /sys/fs/cgroup/cpu.max || return 1
  [ "$quota" = "max" ] && return 1
  [ "${period:-0}" -gt 0 ] || return 1
  ceildiv "$quota" "$period"
}

quota_v1() {
  [ -r /sys/fs/cgroup/cpu/cpu.cfs_quota_us ] || return 1
  [ -r /sys/fs/cgroup/cpu/cpu.cfs_period_us ] || return 1
  quota=$(cat /sys/fs/cgroup/cpu/cpu.cfs_quota_us)
  period=$(cat /sys/fs/cgroup/cpu/cpu.cfs_period_us)
  [ "$quota" = "-1" ] && return 1
  [ "${period:-0}" -gt 0 ] || return 1
  ceildiv "$quota" "$period"
}

online=$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 1)

if [ -n "${GRAAL_NGINX_WORKER_PROCESSES:-}" ]; then
  workers="$GRAAL_NGINX_WORKER_PROCESSES"
  source="GRAAL_NGINX_WORKER_PROCESSES"
elif workers=$(quota_v2 || quota_v1); then
  source="quota CPU du cgroup"
  # Jamais plus que les cœurs réellement visibles, jamais moins de 1.
  [ "$workers" -gt "$online" ] && workers="$online"
else
  # Aucune limite CPU posée : on retombe sur les cœurs visibles, comme `auto`.
  workers="$online"
  source="aucun quota, repli sur les cœurs visibles"
fi
[ "$workers" -ge 1 ] 2>/dev/null || workers=1

printf 'worker_processes %s;\n' "$workers" > "$OUTPUT_DIR/main-workers.conf"
log "worker_processes $workers ($source, $online cœurs visibles)"
