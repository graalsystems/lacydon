# ADR 0114, lot K3b : les jetons de délégation Hadoop qu'un client a obtenus lui-même (`hdfs fetchdt`) et posés dans un
# Secret du namespace de son infrastructure. Script FIXE (inclus tel quel par _kerberos.ftl, sans interpolation), joué
# par l'init-container `hadoop-tokens` de la PLATEFORME, seul à monter ce Secret (que graal ne lit jamais : c'est le
# kubelet qui le monte). Il vérifie que la clé est un fichier de jetons de Hadoop (en-tête « HDTS » de
# Credentials#writeTokenStorageToStream) et la recopie, 0440, dans un volume EN MÉMOIRE que les conteneurs qui parlent à
# HDFS montent en LECTURE SEULE (HADOOP_TOKEN_FILE_LOCATION). Ainsi un autre Secret du namespace — le jeton d'un compte de
# service, un mot de passe — n'atteint jamais le code de l'utilisateur. Ni kinit, ni KDC : graal ne renouvelle pas les
# jetons (ils vivent jusqu'au renew-interval du namenode, ou jusqu'à leur annulation par le client).
# Un échec écrit sa raison NOMMÉE dans le message de fin du conteneur (relu par RunEventWatcher), sortie 3 : le Job échoue
# au premier essai. Rien du contenu au journal : sa taille seulement.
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
# Le krb5.conf du run : [libdefaults] seul (realm par défaut, AUCUN KDC), rendu par graal-api (GRAAL_KRB5_CONF). L'UGI de
# Hadoop en mode kerberos exige un realm par défaut (« Cannot locate default realm », mesuré au banc le 2026-11-25).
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
echo "hadoop-tokens : jetons de délégation Hadoop du Secret du cluster posés ($(wc -c < "$D" | tr -d ' ') octets), lecture seule ; principal DÉCLARÉ ${GRAAL_KRB5_PRINCIPAL:-?}, non vérifié (graal ne lit pas les jetons : le namenode les attribue à celui qui les a obtenus)"
