# ADR 0114, lot K3b: the Hadoop delegation tokens that a customer obtained themselves (`hdfs fetchdt`) and put in a
# Secret of the namespace of their infrastructure. FIXED script (included as is by _kerberos.ftl, without
# interpolation), run by the PLATFORM's `hadoop-tokens` init container, the only one to mount this Secret (which
# graal never reads: the kubelet mounts it). It checks that the key is a Hadoop token file ("HDTS" header of
# Credentials#writeTokenStorageToStream) and copies it, 0440, into an IN-MEMORY volume that the containers talking to
# HDFS mount READ-ONLY (HADOOP_TOKEN_FILE_LOCATION). This way another Secret of the namespace — a service account
# token, a password — never reaches the user's code. No kinit, no KDC: graal does not renew the
# tokens (they live until the namenode's renew-interval, or until the customer cancels them).
# A failure writes its EXPLICIT reason into the container's termination message (read back by RunEventWatcher),
# exit 3: the Job fails at the first attempt. Nothing of the content in the log: only its size.
set -u
umask 027
S="${GRAAL_HADOOP_TOKENS_SOURCE:-/hadoop-tokens-source/tokens}"
D="${GRAAL_HADOOP_TOKENS_DIR:-/hadoop-tokens}/tokens"
T="${GRAAL_KRB5_TERMINATION:-/dev/termination-log}"
graal_tokens_fail() {
  printf '%s: %s' "$1" "$2" > "$T" 2>/dev/null || true
  echo "hadoop-tokens : $1 — $2" >&2
  exit 3
}
if [ ! -s "$S" ]; then
  graal_tokens_fail KERBEROS_DELEGATION_TOKEN_NOT_FOUND "no Hadoop delegation tokens in the Secret of the namespace of the infrastructure (Secret or key absent)"
fi
if [ "$(head -c 4 "$S" 2>/dev/null)" != "HDTS" ]; then
  graal_tokens_fail KERBEROS_DELEGATION_TOKEN_INVALID "the key of the Secret is not a Hadoop token storage file (hdfs fetchdt)"
fi
# The run's krb5.conf: [libdefaults] only (default realm, NO KDC), rendered by graal-api (GRAAL_KRB5_CONF).
# Hadoop's UGI in kerberos mode requires a default realm ("Cannot locate default realm", measured on the test bench
# on 2026-11-25).
C="$(dirname "$D")/krb5.conf"
rm -f "$C"
if ! printf '%s' "${GRAAL_KRB5_CONF:-}" > "$C" 2>/dev/null || ! chmod 0444 "$C" 2>/dev/null; then
  graal_tokens_fail KERBEROS_DELEGATION_TOKEN_INVALID "the krb5.conf of the run could not be written"
fi
rm -f "$D"
if ! cat "$S" > "$D" 2>/dev/null || ! chmod 0440 "$D" 2>/dev/null; then
  rm -f "$D"
  graal_tokens_fail KERBEROS_DELEGATION_TOKEN_INVALID "the tokens could not be written for the run"
fi
echo "hadoop-tokens: Hadoop delegation tokens from the cluster Secret set ($(wc -c < "$D" | tr -d ' ') bytes), read-only; DECLARED principal ${GRAAL_KRB5_PRINCIPAL:-?}, not verified (graal does not read the tokens: the namenode attributes them to whoever obtained them)"
