# ADR 0114, lot K1 : le ticket Kerberos d'un run, obtenu et RENOUVELÉ par la plateforme depuis la keytab, qui ne quitte
# jamais ses deux conteneurs. Script FIXE (inclus tel quel par _kerberos.ftl, sans interpolation) ; tout arrive par
# l'environnement. Deux modes (GRAAL_KRB5_MODE) :
#
#   init  — l'init-container `kinit` (ordinaire) : écrit le krb5.conf rendu par graal-api (GRAAL_KRB5_CONF), décode la
#           keytab (GRAAL_KRB5_KEYTAB, secretKeyRef du Secret du run, CE conteneur seul) dans le volume EN MÉMOIRE de la
#           keytab, obtient le premier ticket. Un pod NEUF n'est admis par la politique réseau qu'après quelques secondes
#           (k3s, mesuré le 2026-11-08) : KDC injoignable et principal inconnu (KDC géré en cours de rollout) sont
#           réessayés (GRAAL_KRB5_TRIES fois, 3 s d'écart). Un échec écrit sa raison NOMMÉE dans le message de fin du
#           conteneur (/dev/termination-log, relu par RunEventWatcher) : code 3 pour une panne qui ne se corrige pas en
#           relançant (le Job échoue aussitôt, podFailurePolicy), 4 pour un KDC toujours injoignable (les essais du job
#           s'appliquent).
#   init, identité `password` (ADR 0114, lot K2, PR 3) — GRAAL_KRB5_PASSWORD (secretKeyRef, CE conteneur seul) au lieu
#           de la keytab : le base64 de la valeur du secret, décodé dans le MÊME volume en mémoire ($K/run.password, 0400),
#           donné à `kinit "$P"` sur son ENTRÉE (MIT 1.21.3 de la toolbox lit le mot de passe sur stdin, une ligne :
#           mesuré le 2026-11-25), jamais en argument ni dans l'environnement d'un autre processus. Un mot de passe faux
#           (« Password incorrect », « Preauthentication failed ») : KERBEROS_KEY_MISMATCH DÉFINITIF, sortie 3, AUCUN
#           nouvel essai — un Active Directory verrouille le compte au bout de quelques échecs.
#   init, identité `cluster-secret` (ADR 0114, lot K3) — GRAAL_KRB5_KEYTAB_SOURCE : le chemin de la keytab d'un Secret du
#           namespace de l'infrastructure, que graal ne lit jamais (le kubelet la monte en lecture seule dans CE conteneur
#           seul) ; recopiée 0400 dans le volume en mémoire. Absente : KERBEROS_KEYTAB_SECRET_NOT_FOUND, sortie 3.
#   renew — le sidecar NATIF `krb5-renew` (init-container restartPolicy: Always) : refait un kinit depuis la keytab
#           quand il reste un tiers de la vie du ticket, l'écrit à côté puis le renomme (atomique : un lecteur voit
#           l'ancien ou le nouveau, jamais un cache à moitié écrit). Un renouvellement en échec est réessayé (15 s, puis
#           jusqu'à 5 min) tant que le ticket vit ; la raison nommée est tenue à jour dans le message de fin, relu si
#           le run échoue. SIGTERM (fin du conteneur principal : le kubelet arrête les sidecars) : keytab effacée, sortie 0
#           — le sidecar n'empêche jamais la fin du Job. Identité `password` : le même, depuis $K/run.password (effacé au
#           SIGTERM comme la keytab).
#
# Le conteneur principal ne monte que le volume du cache et du krb5.conf, en LECTURE SEULE ; jamais celui de la keytab.
# Ni trace du shell, ni keytab, ni ticket au journal : le principal, le code et le message de kinit (qui ne porte que
# des noms). Outils : sh, kinit, klist, date, base64 (image toolbox, MIT 1.21.3). Joué en vrai par KerberosTicketScriptTest.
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

# Le message de kinit → la raison nommée (messages de MIT 1.21.3, relevés le 2026-11-22 contre l'image du KDC géré).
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

# La date d'une ligne de klist (MM/JJ/AA HH:MM:SS) en secondes : busybox (date -D), sinon GNU.
graal_krb5_epoch() {
  date -D '%m/%d/%y %H:%M:%S' -d "$1" +%s 2>/dev/null || date -d "$1" +%s 2>/dev/null
}

# « début fin » du TGT du cache, en secondes ; rien si le cache est illisible.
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

# Un ticket depuis la keytab, écrit à côté du cache puis renommé. 0, sinon GRAAL_KRB5_ERROR / GRAAL_KRB5_MESSAGE.
graal_krb5_kinit() {
  rm -f "$D/.ccache.new"
  # En arrière-plan puis attendu : un SIGTERM du kubelet arrête le sidecar AUSSITÔT, même pendant un kinit vers un KDC
  # qui ne répond pas (revue sécurité du 2026-11-22, n° 4) — graal_krb5_stop tue ce kinit et efface la keytab.
  # Identité `password` (lot K2) : le mot de passe sur l'ENTRÉE de kinit, depuis le fichier 0400 ; l'invite de MIT
  # (« Password for … : ») part sur la sortie, jetée.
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
  # Échéance du Job ou pod supprimé PENDANT les essais : keytab effacée, kinit en cours tué (contre-revue du 2026-11-22, B-3).
  trap '[ -n "${graal_krb5_kpid:-}" ] && kill "$graal_krb5_kpid" 2>/dev/null; [ -n "${graal_krb5_sleep:-}" ] && kill "$graal_krb5_sleep" 2>/dev/null; rm -f "$KT" "$PW"; exit 143' TERM INT
  if [ -z "$P" ]; then
    GRAAL_KRB5_ERROR=KERBEROS_KINIT_FAILED; GRAAL_KRB5_MESSAGE="no principal"
    graal_krb5_fail 3
  fi
  rm -f "$D/krb5.conf"
  printf '%s' "${GRAAL_KRB5_CONF:-}" > "$D/krb5.conf" && chmod 0444 "$D/krb5.conf"
  rm -f "$KT" "$PW"
  if [ -n "${GRAAL_KRB5_PASSWORD:-}" ]; then
    # Identité `password` (lot K2) : 0400 dès sa création (umask 077), jamais au journal.
    if ! printf '%s' "$GRAAL_KRB5_PASSWORD" | base64 -d > "$PW" 2>/dev/null || [ ! -s "$PW" ]; then
      rm -f "$PW"
      unset GRAAL_KRB5_PASSWORD
      GRAAL_KRB5_ERROR=KERBEROS_PASSWORD_INVALID; GRAAL_KRB5_MESSAGE="unreadable password (base64 of the run Secret)"
      graal_krb5_fail 3
    fi
    unset GRAAL_KRB5_PASSWORD
    chmod 0400 "$PW"
  elif [ -n "${GRAAL_KRB5_KEYTAB_SOURCE:-}" ]; then
    # Lot K3 : la keytab d'un Secret du namespace de l'infrastructure, montée en LECTURE SEULE par le kubelet dans CE
    # conteneur seul (graal ne l'a jamais lue). Recopiée 0400 dans le volume en mémoire, d'où le sidecar renouvelle.
    # Secret ou clé absents (volume optional) : raison NOMMÉE, sortie 3, AUCUN kinit.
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
          echo "kinit : $GRAAL_KRB5_ERROR, nouvel essai ($n/${GRAAL_KRB5_TRIES:-10}) — $GRAAL_KRB5_MESSAGE" >&2
          graal_krb5_pause "${GRAAL_KRB5_RETRY_SECONDS:-3}"
          continue
        fi ;;
    esac
    rm -f "$KT" "$PW"
    # Un KDC toujours injoignable peut revenir : les essais du job s'appliquent (4). Le reste ne se corrige pas seul (3).
    if [ "$GRAAL_KRB5_ERROR" = KERBEROS_KDC_UNREACHABLE ]; then graal_krb5_fail 4; fi
    graal_krb5_fail 3
  done
  times="$(graal_krb5_times)" || times=""
  # shellcheck disable=SC2086
  set -- $times
  echo "kinit : ticket du run ouvert pour $P$([ "$#" -eq 2 ] && echo " (valable jusqu'au $(graal_krb5_iso "$2"))")"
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
  echo "krb5-renew : fin du run, keytab effacée"
  exit 0
}

graal_krb5_renew() {
  trap graal_krb5_stop TERM INT
  if [ -s "$KT" ] || [ -s "$PW" ]; then
    : > "$T" 2>/dev/null || true
  else
    # Le sidecar a redémarré après la fin d'un run, ou le volume a été vidé : rien à renouveler, la raison est dite.
    printf 'KERBEROS_KEYTAB_INVALID: no keytab in the volume of the sidecar' > "$T" 2>/dev/null || true
    echo "krb5-renew : KERBEROS_KEYTAB_INVALID — keytab absente du volume du sidecar" >&2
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
      # Et au plus tard GRAAL_KRB5_RENEW_MARGIN (240 s) avant l'échéance. 240 = 120 + 60 + 60 : un Active Directory refuse
      # tout ticket de service demandé avec un TGT à 120 s ou moins de sa fin (Samba 4.20.6 : « Ticket expired », mesuré
      # le 2026-11-24 — 125 s restantes acceptées, 115 s refusées) ; Hadoop ne relit le cache qu'une fois par minute au
      # plus (hadoop.kerberos.min.seconds.before.relogin, 60 s : « Failed to find any Kerberos tgt », banc du 2026-11-23) ;
      # 60 s de marge. Sans effet sur un ticket de plus de 12 min (le tiers restant l'emporte : 3 h 20 pour 10 h).
      [ "$at" -le $((end - ${GRAAL_KRB5_RENEW_MARGIN:-240})) ] || at=$((end - ${GRAAL_KRB5_RENEW_MARGIN:-240}))
      # Jamais plus d'un kinit par GRAAL_KRB5_RENEW_RETRY_MIN (15 s), même si le dernier tiers est déjà atteint (ticket
      # très court, horloge du pod en avance, fin bornée par l'expiration du principal) — contre-revue du 2026-11-22, B-2.
      [ "$at" -ge $((last + ${GRAAL_KRB5_RENEW_RETRY_MIN:-15})) ] || at=$((last + ${GRAAL_KRB5_RENEW_RETRY_MIN:-15}))
    else
      # Durée du ticket illisible (klist, sidecar redémarré sans ticket) : un ticket tout de suite, puis un toutes les
      # GRAAL_KRB5_BLIND_RENEW_SECONDS (300 s), jamais une rafale vers le KDC (revue sécurité du 2026-11-22, n° 3).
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
      echo "krb5-renew : ticket renouvelé pour $P$([ "$#" -eq 2 ] && echo ", valable jusqu'au $(graal_krb5_iso "$2")" || echo ", durée illisible : prochain dans ${GRAAL_KRB5_BLIND_RENEW_SECONDS:-300} s")"
      continue
    fi
    fails=$((fails + 1))
    left=$((end - now))
    printf '%s: %s failed attempt(s), the ticket is valid until %s: %s' "$GRAAL_KRB5_ERROR" "$fails" \
      "$(graal_krb5_iso "$end")" "$GRAAL_KRB5_MESSAGE" > "$T" 2>/dev/null || true
    echo "krb5-renew : $GRAAL_KRB5_ERROR, renouvellement en échec ($fails), ticket valable encore ${left} s — $GRAAL_KRB5_MESSAGE" >&2
    # Une panne qui ne se corrige pas en relançant (clé ou kvno faux, principal désactivé ou inconnu, keytab illisible,
    # realm ou chiffrement refusés) : PLUS AUCUN kinit jusqu'au SIGTERM. Réessayer enverrait au KDC une demande en échec
    # toutes les 5 min, dans CHAQUE pod du run : un AD verrouille le compte de service du client au bout de quelques-unes
    # (contre-revue sécurité du 2026-11-23, n° 1). La raison reste dans le message de fin ; la keytab, inutile, est effacée.
    case "$GRAAL_KRB5_ERROR" in
      KERBEROS_KEY_MISMATCH|KERBEROS_PRINCIPAL_DISABLED|KERBEROS_PRINCIPAL_UNKNOWN|KERBEROS_KEYTAB_INVALID|KERBEROS_KEYTAB_NO_KEY|KERBEROS_REALM_UNKNOWN|KERBEROS_ENCTYPE_REFUSED|KERBEROS_PASSWORD_INVALID)
        rm -f "$KT" "$PW"
        echo "krb5-renew : $GRAAL_KRB5_ERROR est définitif, plus aucun renouvellement (le ticket vit jusqu'à son échéance)" >&2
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
