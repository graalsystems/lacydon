# ADR 0114, lot K1: the Kerberos ticket of a run, obtained and RENEWED by the platform from the keytab, which never
# leaves its two containers. FIXED script (included as is by _kerberos.ftl, without interpolation); everything comes
# through the environment. Two modes (GRAAL_KRB5_MODE):
#
#   init  — the `kinit` init container (ordinary): writes the krb5.conf rendered by graal-api (GRAAL_KRB5_CONF), decodes
#           the keytab (GRAAL_KRB5_KEYTAB, secretKeyRef of the run's Secret, THIS container only) into the IN-MEMORY
#           keytab volume, obtains the first ticket. A NEW pod is only admitted by the network policy after a few seconds
#           (k3s, measured on 2026-11-08): unreachable KDC and unknown principal (managed KDC being rolled out) are
#           retried (GRAAL_KRB5_TRIES times, 3 s apart). A failure writes its EXPLICIT reason into the container's
#           termination message (/dev/termination-log, read back by RunEventWatcher): code 3 for a failure that rerunning
#           cannot fix (the Job fails at once, podFailurePolicy), 4 for a KDC still unreachable (the job's attempts
#           apply).
#   init, `password` identity (ADR 0114, lot K2, PR 3) — GRAAL_KRB5_PASSWORD (secretKeyRef, THIS container only) instead
#           of the keytab: the base64 of the secret value, decoded into the SAME in-memory volume ($K/run.password, 0400),
#           given to `kinit "$P"` on its INPUT (the toolbox MIT 1.21.3 reads the password from stdin, one line:
#           measured on 2026-11-25), never as an argument nor in another process's environment. A wrong password
#           ("Password incorrect", "Preauthentication failed"): KERBEROS_KEY_MISMATCH, FINAL, exit 3, NO
#           further attempt — an Active Directory locks the account after a few failures.
#   init, `cluster-secret` identity (ADR 0114, lot K3) — GRAAL_KRB5_KEYTAB_SOURCE: the path of the keytab of a Secret of
#           the infrastructure's namespace, which graal never reads (the kubelet mounts it read-only in THIS container
#           only); copied 0400 into the in-memory volume. Missing: KERBEROS_KEYTAB_SECRET_NOT_FOUND, exit 3.
#   renew — the NATIVE `krb5-renew` sidecar (init container restartPolicy: Always): redoes a kinit from the keytab
#           when a third of the ticket life remains, writes it aside then renames it (atomic: a reader sees
#           the old one or the new one, never a half-written cache). A failed renewal is retried (15 s, then
#           up to 5 min) as long as the ticket lives; the explicit reason is kept up to date in the termination message,
#           read back if the run fails. SIGTERM (end of the main container: the kubelet stops the sidecars): keytab
#           erased, exit 0 — the sidecar never prevents the Job from ending. `password` identity: the same, from
#           $K/run.password (erased on SIGTERM like the keytab).
#
# The main container only mounts the cache and krb5.conf volume, READ-ONLY; never the keytab one.
# No shell trace, keytab or ticket in the log: the principal, the code and the kinit message (which only carries
# names). Tools: sh, kinit, klist, date, base64 (toolbox image, MIT 1.21.3). Run for real by KerberosTicketScriptTest.
set -u
umask 077
D="${GRAAL_KRB5_DIR:-/krb5}"
K="${GRAAL_KRB5_KEYTAB_DIR:-/krb5-keytab}"
T="${GRAAL_KRB5_TERMINATION:-/dev/termination-log}"
KT="$K/run.keytab"
PW="$K/run.password"
P="${GRAAL_KRB5_PRINCIPAL:-}"
export KRB5_CONFIG="$D/krb5.conf"
GRAAL_KRB5_ERROR=""
GRAAL_KRB5_MESSAGE=""

# The kinit message → the explicit reason (MIT 1.21.3 messages, recorded on 2026-11-22 against the managed KDC
#     image).
graal_krb5_code() {
  case "$1" in
    *"Cannot contact any KDC"*|*"Resource temporarily unavailable"*|*"Cannot resolve network address"*|*"Connection refused"*|*"timed out"*)
      echo KERBEROS_KDC_UNREACHABLE ;;
    *"Keytab contains no suitable keys"*|*"No key table entry found"*)
      echo KERBEROS_KEYTAB_NO_KEY ;;
    *"Unsupported key table format"*|*"Key table file"*|*"Bad format in keytab"*)
      echo KERBEROS_KEYTAB_INVALID ;;
    *"not found in Kerberos database"*)
      echo KERBEROS_PRINCIPAL_UNKNOWN ;;
    *"Clock skew too great"*)
      echo KERBEROS_CLOCK_SKEW ;;
    *"no support for encryption type"*|*"permitted enctype"*)
      echo KERBEROS_ENCTYPE_REFUSED ;;
    *"Preauthentication failed"*|*"Password incorrect"*|*"Decrypt integrity check failed"*|*"Bad encryption type"*)
      echo KERBEROS_KEY_MISMATCH ;;
    *"credentials have been revoked"*|*"entry in database has expired"*|*"Password has expired"*)
      echo KERBEROS_PRINCIPAL_DISABLED ;;
    *"Cannot find KDC for realm"*|*"Realm not local to KDC"*)
      echo KERBEROS_REALM_UNKNOWN ;;
    *)
      echo KERBEROS_KINIT_FAILED ;;
  esac
}

# The date of a klist line (MM/DD/YY HH:MM:SS) in seconds: busybox (date -D), otherwise GNU.
graal_krb5_epoch() {
  date -D '%m/%d/%y %H:%M:%S' -d "$1" +%s 2>/dev/null || date -d "$1" +%s 2>/dev/null
}

# "start end" of the cache TGT, in seconds; nothing if the cache is unreadable.
graal_krb5_times() {
  graal_krb5_line="$(klist -c "FILE:$D/ccache" 2>/dev/null | grep -m 1 ' krbtgt/')" || return 1
  # shellcheck disable=SC2086
  set -- $graal_krb5_line
  [ "$#" -ge 4 ] || return 1
  graal_krb5_s="$(graal_krb5_epoch "$1 $2")" && graal_krb5_e="$(graal_krb5_epoch "$3 $4")" || return 1
  echo "$graal_krb5_s $graal_krb5_e"
}

graal_krb5_iso() {
  date -u -d "@$1" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || echo "$1"
}

# A ticket from the keytab, written next to the cache then renamed. 0, otherwise GRAAL_KRB5_ERROR /
#     GRAAL_KRB5_MESSAGE.
graal_krb5_kinit() {
  rm -f "$D/.ccache.new"
  # In the background then awaited: a SIGTERM from the kubelet stops the sidecar AT ONCE, even during a kinit to
  # a KDC that does not answer (security review of 2026-11-22, no. 4) — graal_krb5_stop kills that kinit and
  # erases the keytab. `password` identity (lot K2): the password on kinit's INPUT, from the 0400 file; the MIT
  # prompt ("Password for …: ") goes to the output, discarded.
  if [ -s "$PW" ]; then
    kinit -c "FILE:$D/.ccache.new" -- "$P" < "$PW" 2>"$K/kinit.err" >/dev/null &
  else
    kinit -k -t "$KT" -c "FILE:$D/.ccache.new" -- "$P" < /dev/null 2>"$K/kinit.err" >/dev/null &
  fi
  graal_krb5_kpid=$!
  wait "$graal_krb5_kpid"
  graal_krb5_rc=$?
  graal_krb5_kpid=""
  if [ "$graal_krb5_rc" -eq 0 ]; then
    if chmod 0640 "$D/.ccache.new" && mv -f "$D/.ccache.new" "$D/ccache"; then
      return 0
    fi
    GRAAL_KRB5_MESSAGE="ticket cache not written in $D"
    GRAAL_KRB5_ERROR=KERBEROS_KINIT_FAILED
    return 1
  fi
  GRAAL_KRB5_MESSAGE="$(sed 's/[^[:print:]]//g' "$K/kinit.err" 2>/dev/null | grep -v '^ *$' | tail -n 1 | cut -c 1-300)"
  [ -n "$GRAAL_KRB5_MESSAGE" ] || GRAAL_KRB5_MESSAGE="kinit failed without a message"
  GRAAL_KRB5_ERROR="$(graal_krb5_code "$GRAAL_KRB5_MESSAGE")"
  rm -f "$D/.ccache.new"
  return 1
}

graal_krb5_init() {
  trap 'rm -f "$D/.ccache.new" "$K/kinit.err"' EXIT
  # Job deadline or pod deleted DURING the attempts: keytab erased, running kinit killed (counter-review of 2026-11-22, B-3).
  trap '[ -n "${graal_krb5_kpid:-}" ] && kill "$graal_krb5_kpid" 2>/dev/null; [ -n "${graal_krb5_sleep:-}" ] && kill "$graal_krb5_sleep" 2>/dev/null; rm -f "$KT" "$PW"; exit 143' TERM INT
  if [ -z "$P" ]; then
    GRAAL_KRB5_ERROR=KERBEROS_KINIT_FAILED; GRAAL_KRB5_MESSAGE="no principal"
    graal_krb5_fail 3
  fi
  rm -f "$D/krb5.conf"
  printf '%s' "${GRAAL_KRB5_CONF:-}" > "$D/krb5.conf" && chmod 0444 "$D/krb5.conf"
  rm -f "$KT" "$PW"
  if [ -n "${GRAAL_KRB5_PASSWORD:-}" ]; then
    # `password` identity (lot K2): 0400 from its creation (umask 077), never in the log.
    if ! printf '%s' "$GRAAL_KRB5_PASSWORD" | base64 -d > "$PW" 2>/dev/null || [ ! -s "$PW" ]; then
      rm -f "$PW"
      unset GRAAL_KRB5_PASSWORD
      GRAAL_KRB5_ERROR=KERBEROS_PASSWORD_INVALID; GRAAL_KRB5_MESSAGE="unreadable password (base64 of the run Secret)"
      graal_krb5_fail 3
    fi
    unset GRAAL_KRB5_PASSWORD
    chmod 0400 "$PW"
  elif [ -n "${GRAAL_KRB5_KEYTAB_SOURCE:-}" ]; then
    # Lot K3: the keytab of a Secret of the infrastructure's namespace, mounted READ-ONLY by the kubelet in THIS
    # container only (graal has never read it). Copied 0400 into the in-memory volume, from which the sidecar renews.
    # Secret or key missing (optional volume): EXPLICIT reason, exit 3, NO kinit.
    if [ ! -s "$GRAAL_KRB5_KEYTAB_SOURCE" ]; then
      GRAAL_KRB5_ERROR=KERBEROS_KEYTAB_SECRET_NOT_FOUND
      GRAAL_KRB5_MESSAGE="no keytab in the Secret of the namespace of the infrastructure (Secret or key absent)"
      graal_krb5_fail 3
    fi
    if ! cat "$GRAAL_KRB5_KEYTAB_SOURCE" > "$KT" 2>/dev/null || [ ! -s "$KT" ]; then
      rm -f "$KT"
      GRAAL_KRB5_ERROR=KERBEROS_KEYTAB_INVALID; GRAAL_KRB5_MESSAGE="unreadable keytab (Secret of the namespace of the infrastructure)"
      graal_krb5_fail 3
    fi
    chmod 0400 "$KT"
  else
    if ! printf '%s' "${GRAAL_KRB5_KEYTAB:-}" | base64 -d > "$KT" 2>/dev/null || [ ! -s "$KT" ]; then
      rm -f "$KT"
      GRAAL_KRB5_ERROR=KERBEROS_KEYTAB_INVALID; GRAAL_KRB5_MESSAGE="unreadable keytab (base64 of the run Secret)"
      graal_krb5_fail 3
    fi
    unset GRAAL_KRB5_KEYTAB
    chmod 0400 "$KT"
  fi
  n=0
  until graal_krb5_kinit; do
    n=$((n + 1))
    case "$GRAAL_KRB5_ERROR" in
      KERBEROS_KDC_UNREACHABLE|KERBEROS_PRINCIPAL_UNKNOWN)
        if [ "$n" -lt "${GRAAL_KRB5_TRIES:-10}" ]; then
          echo "kinit : $GRAAL_KRB5_ERROR, retrying ($n/${GRAAL_KRB5_TRIES:-10}) — $GRAAL_KRB5_MESSAGE" >&2
          graal_krb5_pause "${GRAAL_KRB5_RETRY_SECONDS:-3}"
          continue
        fi ;;
    esac
    rm -f "$KT" "$PW"
    # A KDC still unreachable may come back: the job's attempts apply (4). The rest does not fix itself (3).
    if [ "$GRAAL_KRB5_ERROR" = KERBEROS_KDC_UNREACHABLE ]; then graal_krb5_fail 4; fi
    graal_krb5_fail 3
  done
  times="$(graal_krb5_times)" || times=""
  # shellcheck disable=SC2086
  set -- $times
  echo "kinit: run ticket opened for $P$([ "$#" -eq 2 ] && echo " (valid until $(graal_krb5_iso "$2"))")"
}

graal_krb5_fail() {
  printf '%s: %s' "$GRAAL_KRB5_ERROR" "$GRAAL_KRB5_MESSAGE" > "$T" 2>/dev/null || true
  echo "kinit : $GRAAL_KRB5_ERROR — $GRAAL_KRB5_MESSAGE" >&2
  exit "$1"
}

graal_krb5_pause() {
  sleep "$1" &
  graal_krb5_sleep=$!
  wait "$graal_krb5_sleep" 2>/dev/null || true
  graal_krb5_sleep=""
}

graal_krb5_stop() {
  [ -n "${graal_krb5_sleep:-}" ] && kill "$graal_krb5_sleep" 2>/dev/null
  [ -n "${graal_krb5_kpid:-}" ] && kill "$graal_krb5_kpid" 2>/dev/null
  rm -f "$KT" "$PW" "$D/.ccache.new" "$K/kinit.err"
  echo "krb5-renew: end of run, keytab erased"
  exit 0
}

graal_krb5_renew() {
  trap graal_krb5_stop TERM INT
  if [ -s "$KT" ] || [ -s "$PW" ]; then
    : > "$T" 2>/dev/null || true
  else
    # The sidecar restarted after the end of a run, or the volume was emptied: nothing to renew, the reason is stated.
    printf 'KERBEROS_KEYTAB_INVALID: no keytab in the volume of the sidecar' > "$T" 2>/dev/null || true
    echo "krb5-renew: KERBEROS_KEYTAB_INVALID — keytab missing from the sidecar volume" >&2
  fi
  fails=0
  last=0
  retry="${GRAAL_KRB5_RENEW_RETRY_MIN:-15}"
  while :; do
    now="$(date +%s)"
    times="$(graal_krb5_times)" || times=""
    # shellcheck disable=SC2086
    set -- $times
    if [ "$#" -eq 2 ] && [ "$2" -gt "$1" ]; then
      start=$1 end=$2
      at=$((end - (end - start) / 3))
      # And at the latest GRAAL_KRB5_RENEW_MARGIN (240 s) before expiry. 240 = 120 + 60 + 60: an Active Directory
      # rejects any service ticket requested with a TGT 120 s or less from its end (Samba 4.20.6: "Ticket expired",
      # measured on 2026-11-24 — 125 s remaining accepted, 115 s rejected); Hadoop only rereads the cache once a
      # minute at most (hadoop.kerberos.min.seconds.before.relogin, 60 s: "Failed to find any Kerberos tgt", test
      # bench of 2026-11-23); 60 s of margin. No effect on a ticket longer than 12 min (the remaining third
      # prevails: 3 h 20 for 10 h).
      [ "$at" -le $((end - ${GRAAL_KRB5_RENEW_MARGIN:-240})) ] || at=$((end - ${GRAAL_KRB5_RENEW_MARGIN:-240}))
      # Never more than one kinit per GRAAL_KRB5_RENEW_RETRY_MIN (15 s), even if the last third is already reached (very
      # short ticket, pod clock ahead, end bounded by the principal's expiry) — counter-review of 2026-11-22, B-2.
      [ "$at" -ge $((last + ${GRAAL_KRB5_RENEW_RETRY_MIN:-15})) ] || at=$((last + ${GRAAL_KRB5_RENEW_RETRY_MIN:-15}))
    else
      # Unreadable ticket lifetime (klist, sidecar restarted without a ticket): one ticket right away, then one every
      # GRAAL_KRB5_BLIND_RENEW_SECONDS (300 s), never a burst towards the KDC (security review of 2026-11-22, no. 3).
      start=$now end=$now at=$((last + ${GRAAL_KRB5_BLIND_RENEW_SECONDS:-300}))
      [ "$last" -gt 0 ] || at=$now
    fi
    if [ "$fails" -eq 0 ] && [ "$at" -gt "$now" ]; then
      graal_krb5_pause $((at - now))
      continue
    fi
    if graal_krb5_kinit; then
      last="$(date +%s)"
      fails=0
      retry="${GRAAL_KRB5_RENEW_RETRY_MIN:-15}"
      : > "$T" 2>/dev/null || true
      times="$(graal_krb5_times)" || times=""
      # shellcheck disable=SC2086
      set -- $times
      echo "krb5-renew: ticket renewed for $P$([ "$#" -eq 2 ] && echo ", valid until $(graal_krb5_iso "$2")" || echo ", lifetime unreadable: next one in ${GRAAL_KRB5_BLIND_RENEW_SECONDS:-300} s")"
      continue
    fi
    fails=$((fails + 1))
    left=$((end - now))
    printf '%s: %s failed attempt(s), the ticket is valid until %s: %s' "$GRAAL_KRB5_ERROR" "$fails" \
      "$(graal_krb5_iso "$end")" "$GRAAL_KRB5_MESSAGE" > "$T" 2>/dev/null || true
    echo "krb5-renew: $GRAAL_KRB5_ERROR, renewal failing ($fails), ticket still valid for ${left} s — $GRAAL_KRB5_MESSAGE" >&2
    # A failure that rerunning cannot fix (wrong key or kvno, disabled or unknown principal, unreadable keytab,
    # rejected realm or encryption): NO MORE kinit until SIGTERM. Retrying would send the KDC a failing request
    # every 5 min, from EVERY pod of the run: an AD locks the customer's service account after a few of them
    # (security counter-review of 2026-11-23, no. 1). The reason stays in the termination message; the keytab, now useless,
    # is erased.
    case "$GRAAL_KRB5_ERROR" in
      KERBEROS_KEY_MISMATCH|KERBEROS_PRINCIPAL_DISABLED|KERBEROS_PRINCIPAL_UNKNOWN|KERBEROS_KEYTAB_INVALID|KERBEROS_KEYTAB_NO_KEY|KERBEROS_REALM_UNKNOWN|KERBEROS_ENCTYPE_REFUSED|KERBEROS_PASSWORD_INVALID)
        rm -f "$KT" "$PW"
        echo "krb5-renew: $GRAAL_KRB5_ERROR is final, no more renewals (the ticket lives until it expires)" >&2
        while :; do graal_krb5_pause 3600; done ;;
    esac
    graal_krb5_pause "$retry"
    retry=$((retry * 2))
    [ "$retry" -le "${GRAAL_KRB5_RENEW_RETRY_MAX:-300}" ] || retry="${GRAAL_KRB5_RENEW_RETRY_MAX:-300}"
  done
}

case "${GRAAL_KRB5_MODE:-}" in
  init) graal_krb5_init ;;
  renew) graal_krb5_renew ;;
  *) echo "kerberos-ticket : GRAAL_KRB5_MODE init ou renew" >&2; exit 2 ;;
esac
