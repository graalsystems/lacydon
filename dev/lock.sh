#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The two locks of the shared workstation (rule of 2026-10-04), in one command.
#
#   dev/lock.sh heavy          <duration> -- <command…>   # Maven verify, docker build (memory)
#   dev/lock.sh stack-a        <duration> -- <command…>   # what reads or modifies stack A or k3d
#   dev/lock.sh heavy+stack-a  <duration> -- <command…>   # image rebuild THEN k3d: both
#
#   <duration>: that of `timeout` (`90m`, `600`…), LOCK WAIT INCLUDED; beyond it, SIGTERM then
#   SIGKILL 60 s later. No wait is infinite.
#
# Why. A c6 verify held `/tmp/graal-pile-a.lock` for 4 h, blocked by a Spring Boot shutdown
# race: everything else was waiting for a lock that protected nothing anymore. Hence TWO locks
# (memory on one side, the state of stack A and k3d on the other) and an ALWAYS bounded duration.
#
#   /tmp/graal-verrous/lourd.lock   : `mvnw verify`, `docker build` (dev/k3d/platform/build-images.sh,
#                                     dev/api-image.sh --build).
#   /tmp/graal-verrous/pile-a.lock  : seed, `test:live`, dev/k3d/platform/up.sh,
#                                     dev/k3d/platform/checks/two-replicas.sh, smoke --k3d.
#
# A 0777 FOLDER WITHOUT the sticky bit, not /tmp directly (2026-11-06). Two accounts share this workstation;
# in /tmp (sticky), Linux refuses to open with O_CREAT the file of ANOTHER account (fs.protected_regular=2):
# `flock: cannot open lock file /tmp/graal-heavy.lock: Permission denied`, and the two accounts no longer
# coordinated at all. Outside a sticky folder, the rule does not apply: each opens the other's lock
# for reading, which is enough for flock.
#   dev/lock.sh path heavy|stack-a   # the path of the lock (folder created if needed), for a script that
#                                    # calls flock itself
#
# FIXED order when both are needed: heavy, then stack-a — never the reverse (deadlock).
# Form: `timeout --kill-after=60 <duration> flock -x -o <lock> …`.
#   - the timeout ENCOMPASSES the wait: a lock held by an orphan no longer blocks forever (on
#     2026-10-04, a job held `heavy` for 8 h while waiting for `stack-a`, kept by two orphan
#     port-forwards that had inherited the descriptor);
#   - `-o` closes the lock descriptor BEFORE the exec: the command and its children, even started in
#     the background, never keep it. Only the flock process holds it, and it dies with it.
# The held locks are exported (GRAAL_HEAVY_LOCK=1, GRAAL_STACK_A_LOCK=1): the dev/ scripts
# use them to WARN when started without them (they never take the lock again
# themselves: a child taking its parent's lock again would wait for it forever).
set -euo pipefail

# The lock paths (graal-verrous/, lourd.lock, pile-a.lock) are kept so that older checkouts still exclude each other.
FOLDER=/tmp/graal-verrous
# Overridable for the launcher's TESTS only (disposable files); never in normal use.
HEAVY=${GRAAL_HEAVY_LOCK_FILE:-$FOLDER/lourd.lock}
PILE_A=${GRAAL_STACK_A_LOCK_FILE:-$FOLDER/pile-a.lock}

usage() { printf 'usage: %s heavy|stack-a|heavy+stack-a <duration> -- <command…> | path heavy|stack-a\n' "$0" >&2; exit 2; }

# The shared folder: 0777 and WITHOUT sticky (mkdir -m ignores the umask). A sticky folder would bring the refusal back.
folder() {
  case "$HEAVY$PILE_A" in "$FOLDER"/*) ;; *) return 0 ;; esac
  [ -d "$FOLDER" ] || mkdir -m 0777 "$FOLDER" 2>/dev/null || [ -d "$FOLDER" ] \
    || { printf 'lock: cannot create %s\n' "$FOLDER" >&2; exit 2; }
  if [ -k "$FOLDER" ] || [ "$(stat -c %a "$FOLDER")" != 777 ]; then
    printf 'lock: %s must be 0777 without the sticky bit (seen: %s, owner %s) — otherwise another account cannot open the lock\n' \
      "$FOLDER" "$(stat -c %A "$FOLDER")" "$(stat -c %U "$FOLDER")" >&2
    exit 2
  fi
}

if [ "${1:-}" = path ]; then
  folder
  case "${2:-}" in heavy) printf '%s\n' "$HEAVY" ;; stack-a) printf '%s\n' "$PILE_A" ;; *) usage ;; esac
  exit 0
fi
[ $# -ge 4 ] || usage
what=$1 duration=$2
[ "$3" = "--" ] || usage
shift 3
folder

case "$what" in
  heavy)
    exec env GRAAL_HEAVY_LOCK=1 timeout --kill-after=60 "$duration" flock -x -o "$HEAVY" "$@" ;;
  stack-a)
    exec env GRAAL_STACK_A_LOCK=1 timeout --kill-after=60 "$duration" flock -x -o "$PILE_A" "$@" ;;
  heavy+stack-a)
    # The second lock is taken UNDER the first; a single duration bounds the whole, waits included.
    exec env GRAAL_HEAVY_LOCK=1 GRAAL_STACK_A_LOCK=1 \
      timeout --kill-after=60 "$duration" flock -x -o "$HEAVY" flock -x -o "$PILE_A" "$@" ;;
  *) usage ;;
esac
