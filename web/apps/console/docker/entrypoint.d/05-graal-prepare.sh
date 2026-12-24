#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# vim:sw=2:ts=2:sts=2:et
#
# Preparation of the console startup. This script fixes TWO defects of the upstream image
# (`nginxinc/nginx-unprivileged:1.29-alpine`) observed while bringing the platform up on k3d.
#
# 1. `20-envsubst-on-templates.sh` **does not create** its output directory. On a path that
#    does not exist, its `[ -w "$output_dir" ]` is false: it logs
#    "ERROR: … is not writable" then **exits successfully** (`return 0`). No template is
#    rendered, hence no `server` block, hence nothing listens on 8080 and the pod goes into CrashLoop
#    with probes in "connection refused". The `mkdir -p` below is enough to repair it,
#    and it must run BEFORE 20 (hence the 05 prefix).
#
# 2. `30-tune-worker-processes.sh` (NGINX_ENTRYPOINT_WORKER_PROCESSES_AUTOTUNE) does a
#    `sed -i` on /etc/nginx/nginx.conf. It cannot work here: the rootfs is read-only
#    (and our `COPY` moreover made the file root:root while we run as 101).
#    It fails silently, `worker_processes auto` stays, and we measure **24 workers for a
#    limit of 200 m of CPU** — one worker per node core, then the OOMKill. So we compute the
#    number of workers here, from the cgroup CPU quota, and write it into a file in
#    /tmp included by nginx.conf: no write in /etc, compatible with `--read-only`.
set -eu

ME=$(basename "$0")
OUTPUT_DIR="${NGINX_ENVSUBST_OUTPUT_DIR:-/etc/nginx/conf.d}"

log() {
  [ -n "${NGINX_ENTRYPOINT_QUIET_LOGS:-}" ] || echo "$ME: $*"
}

# --- defect 1: the envsubst output directory ------------------------------------------------
mkdir -p "$OUTPUT_DIR"
if [ ! -w "$OUTPUT_DIR" ]; then
  echo >&2 "$ME: fatal error: $OUTPUT_DIR is not writable; nginx would have no server block."
  exit 1
fi
log "output directory ready: $OUTPUT_DIR"

# --- defect 2: worker_processes derived from the CPU quota ----------------------------------
ceildiv() { echo $(( ($1 + $2 - 1) / $2 )); }

# cgroup v2: "<quota> <period>", or "max <period>" when no limit is set.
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
  # Never more than the cores actually visible, never less than 1.
  [ "$workers" -gt "$online" ] && workers="$online"
else
  # No CPU limit set: fall back to the visible cores, like `auto`.
  workers="$online"
  source="no quota, falling back to the visible cores"
fi
[ "$workers" -ge 1 ] 2>/dev/null || workers=1

printf 'worker_processes %s;\n' "$workers" > "$OUTPUT_DIR/main-workers.conf"
log "worker_processes $workers ($source, $online visible cores)"
