#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal-kdc.sh — construit la base du KDC en mémoire, puis remplace le processus par krb5kdc.
#
# Entrées :
#   GRAAL_KDC_REALM        le realm (majuscules, chiffres, points, tirets)
#   GRAAL_KDC_PRINCIPALS   « nom:kvno » ou « nom:kvno:sso » séparés par des espaces (nom sans realm ;
#                          ex. run/<projet>:1 hive/hms.ns.svc:2 alice:1:sso)
#   GRAAL_KDC_PKINIT       1 : PKINIT actif (lot KG2a) ; toute autre valeur ou absent : inactif
#   GRAAL_KDC_TRUSTS       confiances inter-realms (lot KG3) : « PARTENAIRE:in:kvno » ou « PARTENAIRE:in:kvno:précédent »
#                          séparés par des espaces, 5 au plus ; « in » = les principaux du PARTENAIRE (l'AD du client)
#                          obtiennent des tickets des services de CE realm (krbtgt/REALM@PARTENAIRE) ; « précédent » =
#                          kvno - 1, dont la clé est GARDÉE (rotation sans coupure : l'AD chiffre avec l'ancien mot de
#                          passe tant que son administrateur n'a pas posé le nouveau). « out » et « both » (ce realm vers le
#                          partenaire) sont REFUSÉS : improuvables contre Samba AD 4.20.6 (PAC exigé), aucun krbtgt sortant.
#                          ex. AD.ACME.FR:in:1  AD.ACME.FR:in:3:2
#   GRAAL_KDC_USER_MAXLIFE la durée de vie MAXIMALE d'un ticket d'utilisateur (principal sso) : « <n>m » ou « <n>h »,
#                          de 5 min à 10 h (max_life du realm) ; absent : 8h (revue de DK1, 2026-12-06 ; graal-api ne la
#                          pose que si elle diffère de 8 h). Un TGT émis avant une révocation sert jusqu'à sa fin.
#   GRAAL_KDC_ROOT_FILE    la clé racine, 64 hex (défaut /etc/graal-kdc/root)
#   GRAAL_KDC_PORT         le port d'écoute (défaut 8888)
#   GRAAL_KDC_DIR          le répertoire de travail, en mémoire (défaut /var/lib/graal-kdc)
#
# Dérivation (graal-api fait EXACTEMENT la même, KdcKeys.java) :
#   secret(info) = hex(HMAC-SHA256(clé = root, message = "graal-kdc/v1|" + info))
#   clé maîtresse = secret("master|" + REALM)
#   krbtgt        = secret("principal|krbtgt/REALM@REALM|1")
#   principal     = secret("principal|" + nom + "@" + REALM + "|" + kvno)
#   confiance     = secret("trust|" + REALM + "|" + PARTENAIRE + "|" + kvno)  (lot KG3 : le MOT DE PASSE de confiance
#                   que l'administrateur du partenaire pose dans son AD ; sel MIT par défaut du krbtgt, AES seul)
# Les secrets passent par stdin de kadmin.local et kdb5_util (jamais par argv), sauf la clé racine que reçoit openssl.
#
# Principal « sso » (utilisateur, ticket par PKINIT seulement, KdcPkinit.java) : créé SANS clé (-nokey), donc aucun
# mot de passe ne l'ouvre ; pré-authentification requise, tickets de GRAAL_KDC_USER_MAXLIFE au plus (8 h par défaut), jamais renouvelables. Le kvno n'y
# sert qu'à l'identité de l'entrée. Refusé si PKINIT est inactif.
#
# PKINIT (GRAAL_KDC_PKINIT=1) — dérivé de la clé racine, calculé ICI au démarrage, rien de plus dans le Secret :
#   scalaire(info) = secret(info) lu comme un entier de 256 bits, réduit modulo n (ordre de P-256), non nul
#   clé de l'autorité = scalaire("pkinit-ca|" + REALM)     clé du KDC = scalaire("pkinit-kdc|" + REALM)
#   autorité : sujet O=graal, OU=REALM, CN=graal-kdc PKINIT CA, CA:TRUE, du 2026-01-01 au 9999-12-31
#   KDC      : EKU id-pkinit-KPKdc, SAN krbtgt/REALM@REALM (KRB5PrincipalName), signé par l'autorité, mêmes dates
# graal-api calcule la même autorité (mêmes sujet, clé, identifiant de clé) et signe les certificats des utilisateurs ;
# la clé de l'autorité est effacée ici dès le certificat du KDC signé. Pas de CRL : un certificat d'utilisateur vit
# 5 minutes. Un principal non « sso » refuse tout certificat (pkinit_cert_match impossible à satisfaire).
#
# Confiances (lot KG3, GRAAL_KDC_TRUSTS) : les krbtgt inter-realms sont créés ICI, jamais par GRAAL_KDC_PRINCIPALS (qui
# refuse toujours krbtgt*). Le KDC ne parle jamais au partenaire (aucune sortie réseau) : la confiance n'est qu'une clé
# partagée, dans un seul sens (le partenaire vers ce realm : aucun krbtgt/PARTENAIRE@REALM n'existe ici ; une fuite de la
# clé racine ne donne rien dans l'AD TANT QUE l'AD n'a pas, lui, d'approbation dans l'autre sens au même mot de passe).
# MIT refuse de lui-même un TGT inter-realms dont le client se dit de CE realm (check_tgs_lineage, « INVALID LINEAGE ») :
# un partenaire ne fabrique ni run/… ni alice@REALM. [capaths] du KDC : PARTENAIRE = { REALM = . } — un client du
# PARTENAIRE vient en direct ; un client d'un AUTRE realm (domaine enfant d'une forêt) n'a pas d'entrée et MIT retombe sur
# le chemin HIÉRARCHIQUE : son transit par le partenaire peut passer. Les services voient x@<realm d'origine>, jamais
# x@REALM : leur auth_to_local doit ancrer exactement @PARTENAIRE (revue KG3 n° 3).
set -euo pipefail
umask 077
export LC_ALL=C

REALM="${GRAAL_KDC_REALM:?GRAAL_KDC_REALM absent}"
PORT="${GRAAL_KDC_PORT:-8888}"
DIR="${GRAAL_KDC_DIR:-/var/lib/graal-kdc}"
ROOT_FILE="${GRAAL_KDC_ROOT_FILE:-/etc/graal-kdc/root}"

[[ "$REALM" =~ ^[A-Z0-9][A-Z0-9.-]{0,62}$ ]] || { echo "graal-kdc: realm invalide" >&2; exit 2; }
[[ "$PORT" =~ ^[0-9]{2,5}$ ]] || { echo "graal-kdc: port invalide" >&2; exit 2; }
ROOT="$(tr -d '\n\r ' < "$ROOT_FILE")"
[[ "$ROOT" =~ ^[0-9a-f]{64}$ ]] || { echo "graal-kdc: clé racine invalide (64 hex attendus) dans $ROOT_FILE" >&2; exit 2; }
PKINIT=0
if [[ "${GRAAL_KDC_PKINIT:-}" == 1 ]]; then PKINIT=1; fi
# La durée maximale des tickets d'utilisateur : en minutes ou en heures entières, de 5 min à 10 h ; toute autre valeur
# arrête le démarrage (code 2), comme un principal refusé.
USER_MAXLIFE="${GRAAL_KDC_USER_MAXLIFE:-8h}"
if [[ "$USER_MAXLIFE" =~ ^([1-9][0-9]{0,2})m$ ]]; then
  (( BASH_REMATCH[1] >= 5 && BASH_REMATCH[1] <= 600 )) || { echo "graal-kdc: GRAAL_KDC_USER_MAXLIFE hors de 5m..10h" >&2; exit 2; }
elif [[ "$USER_MAXLIFE" =~ ^([1-9][0-9]?)h$ ]]; then
  (( BASH_REMATCH[1] <= 10 )) || { echo "graal-kdc: GRAAL_KDC_USER_MAXLIFE hors de 5m..10h" >&2; exit 2; }
else
  echo "graal-kdc: GRAAL_KDC_USER_MAXLIFE invalide (<n>m ou <n>h attendu)" >&2; exit 2
fi

# Les confiances (lot KG3), relues AVANT tout : une entrée refusée arrête le démarrage (code 2), comme un principal.
TRUSTS=()
CAPATHS=""
seen=" "
for entry in ${GRAAL_KDC_TRUSTS:-}; do
  IFS=: read -r partner direction kvno previous extra <<<"$entry"
  # Le partenaire : des labels DNS en majuscules (ni label vide, ni tiret en bord de label), 63 caractères au plus ; jamais
  # ce realm, jamais un realm de graal (GRAAL, *.GRAAL : aucune confiance entre deux KDC gérés).
  if [[ ! "$partner" =~ ^[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?(\.[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?)*$ ]] || (( ${#partner} > 63 )) \
     || [[ "$partner" == GRAAL || "$partner" == *.GRAAL ]] || [[ "$partner" == "$REALM" ]] || [[ "$seen" == *" $partner "* ]] \
     || [[ "$direction" != in ]] || [[ ! "$kvno" =~ ^[1-9][0-9]{0,5}$ ]] || [[ -n "$extra" ]] || [[ "$entry" == *: ]] \
     || { [[ -n "$previous" ]] && [[ "$previous" != "$((kvno - 1))" ]]; } || [[ "$previous" == 0 ]]; then
    echo "graal-kdc: confiance refusée : $entry" >&2; exit 2
  fi
  if (( ${#TRUSTS[@]} >= 5 )); then echo "graal-kdc: confiance refusée : plus de 5 confiances" >&2; exit 2; fi
  seen+="$partner "
  TRUSTS+=("$partner:$kvno:$previous")
  CAPATHS+="  $partner = {
    $REALM = .
  }
"
done
if (( ${#TRUSTS[@]} )); then
  CAPATHS="[capaths]
${CAPATHS}"
fi

secret() {
  printf 'graal-kdc/v1|%s' "$1" | openssl dgst -sha256 -mac HMAC -macopt "hexkey:$ROOT" -r | cut -d' ' -f1
}

# --- PKINIT : arithmétique de 256 bits en bash (tranches de 32 bits), sans autre outil que bash ---------------------
P256_N=ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551
# sub256 a b : a - b, deux nombres de 64 hex avec a >= b.
sub256() {
  local out="" borrow=0 i d
  for ((i = 56; i >= 0; i -= 8)); do
    d=$(( 16#${1:i:8} - 16#${2:i:8} - borrow ))
    if (( d < 0 )); then d=$(( d + 4294967296 )); borrow=1; else borrow=0; fi
    out="$(printf '%08x' "$d")$out"
  done
  printf '%s\n' "$out"
}
# reduce256 v : v mod n, v < 2^256 < 2n donc une soustraction au plus ; vide si le résultat est nul (impossible en
# pratique : probabilité 2^-256).
reduce256() {
  local v="$1"
  [[ ! "$v" < "$P256_N" ]] && v="$(sub256 "$v" "$P256_N")"
  [[ "$v" =~ ^0+$ ]] && return 1
  printf '%s\n' "$v"
}
# ec_key scalaire fichier : la clé privée P-256 de ce scalaire (ECPrivateKey de la RFC 5915, construite par openssl
# asn1parse ; openssl ec en calcule la clé publique). Le scalaire passe par un fichier en mémoire, jamais par argv.
ec_key() {
  local cnf="$PKI/key.cnf" der="$PKI/key.der"
  printf 'asn1=SEQUENCE:k\n[k]\nversion=INTEGER:1\nd=FORMAT:HEX,OCTETSTRING:%s\ncurve=EXP:0,OID:prime256v1\n' "$1" > "$cnf"
  openssl asn1parse -genconf "$cnf" -out "$der" >/dev/null
  rm -f "$cnf"
  openssl ec -inform DER -in "$der" -out "$2" 2>/dev/null
  rm -f "$der"
}
# La matière PKINIT, dans $PKI : ca.crt (l'ancre), kdc.crt et kdc.key ; la clé de l'autorité est effacée à la fin.
pkinit_material() {
  local scalar subject="/O=graal/OU=$REALM" dates=(-startdate 20260101000000Z -enddate 99991231235959Z) log="$PKI/openssl.log"
  mkdir -p "$PKI/issued"
  scalar="$(reduce256 "$(secret "pkinit-ca|$REALM")")" || { echo "graal-kdc: scalaire nul (autorité)" >&2; exit 1; }
  ec_key "$scalar" "$PKI/ca.key"
  scalar="$(reduce256 "$(secret "pkinit-kdc|$REALM")")" || { echo "graal-kdc: scalaire nul (KDC)" >&2; exit 1; }
  ec_key "$scalar" "$PKI/kdc.key"
  unset scalar
  cat > "$PKI/openssl.cnf" <<CONF
[ca]
default_ca = graal
[graal]
database = $PKI/index.txt
new_certs_dir = $PKI/issued
serial = $PKI/serial
default_md = sha256
policy = any
unique_subject = no
copy_extensions = none
email_in_dn = no
[any]
organizationName = supplied
organizationalUnitName = supplied
commonName = supplied
[req]
distinguished_name = dn
[dn]
[ca_ext]
basicConstraints = critical,CA:TRUE
keyUsage = critical,keyCertSign,cRLSign
subjectKeyIdentifier = hash
[kdc_ext]
basicConstraints = critical,CA:FALSE
keyUsage = critical,digitalSignature
extendedKeyUsage = 1.3.6.1.5.2.3.5
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid
subjectAltName = otherName:1.3.6.1.5.2.2;SEQUENCE:kdc_principal
[kdc_principal]
realm = EXP:0,GENERALSTRING:$REALM
principal_name = EXP:1,SEQUENCE:kdc_principal_name
[kdc_principal_name]
name_type = EXP:0,INTEGER:2
name_string = EXP:1,SEQUENCE:kdc_principal_components
[kdc_principal_components]
c1 = GENERALSTRING:krbtgt
c2 = GENERALSTRING:$REALM
CONF
  : > "$PKI/index.txt"
  echo 01 > "$PKI/serial"
  if ! { openssl req -new -config "$PKI/openssl.cnf" -key "$PKI/ca.key" -subj "$subject/CN=graal-kdc PKINIT CA" -out "$PKI/ca.csr" \
      && openssl ca -batch -config "$PKI/openssl.cnf" -selfsign -keyfile "$PKI/ca.key" -in "$PKI/ca.csr" -preserveDN "${dates[@]}" \
           -extensions ca_ext -notext -out "$PKI/ca.crt" \
      && openssl req -new -config "$PKI/openssl.cnf" -key "$PKI/kdc.key" -subj "$subject/CN=krbtgt" -out "$PKI/kdc.csr" \
      && openssl ca -batch -config "$PKI/openssl.cnf" -cert "$PKI/ca.crt" -keyfile "$PKI/ca.key" -in "$PKI/kdc.csr" -preserveDN \
           "${dates[@]}" -extensions kdc_ext -notext -out "$PKI/kdc.crt"; } > "$log" 2>&1; then
    cat "$log" >&2; echo "graal-kdc: la matière PKINIT n'a pas pu être construite" >&2; exit 1
  fi
  rm -rf "$PKI/ca.key" "$PKI"/*.csr "$PKI"/index.txt* "$PKI"/serial* "$PKI/issued" "$PKI/openssl.cnf" "$log"
}

export KRB5_KDC_PROFILE="$DIR/kdc.conf" KRB5_CONFIG="$DIR/krb5.conf"
rm -rf "${DIR:?}"/*
PKI="$DIR/pkinit"
PKINIT_CONF=""
if (( PKINIT )); then
  # Pas de CRL (un certificat d'utilisateur vit 5 minutes), pas d'UPN, EKU id-pkinit-KPClientAuth exigée du client.
  PKINIT_CONF="    pkinit_identity = FILE:$PKI/kdc.crt,$PKI/kdc.key
    pkinit_anchors = FILE:$PKI/ca.crt
    pkinit_indicator = graal-sso
    pkinit_require_crl_checking = false
    pkinit_eku_checking = kpClientAuth
    pkinit_allow_upn = false
"
fi
cat > "$KRB5_KDC_PROFILE" <<CONF
[kdcdefaults]
  kdc_listen = $PORT
  kdc_tcp_listen = $PORT
[dbdefaults]
  disable_last_success = true
  disable_lockout = true
[realms]
  $REALM = {
    database_name = $DIR/principal
    key_stash_file = $DIR/stash
    acl_file = $DIR/kadm5.acl
    master_key_type = aes256-cts-hmac-sha1-96
    supported_enctypes = aes256-cts-hmac-sha1-96:normal aes128-cts-hmac-sha1-96:normal
    max_life = 10h 0m 0s
    max_renewable_life = 7d 0h 0m 0s
    default_principal_flags = +preauth
${PKINIT_CONF}  }
[logging]
  kdc = STDERR
  default = STDERR
CONF
cat > "$KRB5_CONFIG" <<CONF
[libdefaults]
  default_realm = $REALM
  dns_lookup_kdc = false
  dns_lookup_realm = false
  udp_preference_limit = 1
  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96
[realms]
  $REALM = {
    kdc = 127.0.0.1:$PORT
  }
${CAPATHS}
CONF
: > "$DIR/kadm5.acl"

master="$(secret "master|$REALM")"
# kdb5_util lit la clé maîtresse au clavier, deux fois (stdin quand ce n'est pas un terminal).
printf '%s\n%s\n' "$master" "$master" | kdb5_util -r "$REALM" create -s >/dev/null

# Les requêtes de kadmin.local, par stdin : le krbtgt à clé dérivée (kvno 1), puis chaque principal.
script="$DIR/requests"
{
  printf 'cpw -pw %s krbtgt/%s@%s\n' "$(secret "principal|krbtgt/$REALM@$REALM|1")" "$REALM" "$REALM"
  printf 'modprinc -kvno 1 krbtgt/%s@%s\n' "$REALM" "$REALM"
  count=0
  for entry in ${GRAAL_KDC_PRINCIPALS:-}; do
    # nom:kvno ou nom:kvno:sso ; un quatrième champ, ou un troisième autre que sso, est refusé.
    IFS=: read -r name kvno kind extra <<<"$entry"
    if [[ ! "$name" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)?$ ]] || [[ ! "$kvno" =~ ^[1-9][0-9]{0,5}$ ]] \
       || [[ -n "$extra" ]] || [[ -n "$kind" && "$kind" != sso ]] || [[ "$entry" == *: ]] \
       || [[ "$name" == krbtgt* || "$name" == K/M || "$name" == kadmin* || "$name" == kiprop* ]]; then
      echo "graal-kdc: principal refusé : $entry" >&2; exit 2
    fi
    if [[ "$kind" == sso ]]; then
      (( PKINIT )) || { echo "graal-kdc: principal sso sans PKINIT (GRAAL_KDC_PKINIT=1) : $entry" >&2; exit 2; }
      # Sans clé : aucun mot de passe ne l'ouvre ; seul PKINIT délivre son TGT, de GRAAL_KDC_USER_MAXLIFE (8 h) au plus,
      # jamais renouvelable.
      printf 'addprinc -nokey +requires_preauth -allow_renewable -maxlife %s -maxrenewlife 0 %s@%s\n' "$USER_MAXLIFE" "$name" "$REALM"
    else
      printf 'addprinc -pw %s +requires_preauth %s@%s\n' "$(secret "principal|$name@$REALM|$kvno")" "$name" "$REALM"
      printf 'modprinc -kvno %s %s@%s\n' "$kvno" "$name" "$REALM"
      # PKINIT actif : un principal de run ou de service n'accepte AUCUN certificat (expression jamais satisfaite).
      if (( PKINIT )); then printf 'setstr %s@%s pkinit_cert_match <SUBJECT>a^\n' "$name" "$REALM"; fi
    fi
    count=$((count + 1))
  done
  echo "$count" > "$DIR/count"
  # Les krbtgt inter-realms entrants (lot KG3) : krbtgt/REALM@PARTENAIRE, sel MIT par défaut (PARTENAIRE + « krbtgt » +
  # REALM, le même que l'AD), AES seul (supported_enctypes du realm). Avec un précédent : la clé du kvno - 1 d'abord,
  # puis « cpw -keepold » au kvno (cpw ajoute 1) — les deux déchiffrent ; le kvno du ticket de l'AD choisit.
  for trust in "${TRUSTS[@]}"; do
    IFS=: read -r partner kvno previous <<<"$trust"
    first="${previous:-$kvno}"
    printf 'addprinc -pw %s krbtgt/%s@%s\n' "$(secret "trust|$REALM|$partner|$first")" "$REALM" "$partner"
    printf 'modprinc -kvno %s krbtgt/%s@%s\n' "$first" "$REALM" "$partner"
    if [[ -n "$previous" ]]; then
      printf 'cpw -keepold -pw %s krbtgt/%s@%s\n' "$(secret "trust|$REALM|$partner|$kvno")" "$REALM" "$partner"
    fi
  done
} > "$script"
out="$(kadmin.local -r "$REALM" < "$script" 2>&1)" || { echo "graal-kdc: kadmin.local a échoué" >&2; exit 1; }
rm -f "$script"
# kadmin.local continue après une requête refusée : on relit sa sortie (jamais les mots de passe, qui ne s'y trouvent pas).
if grep -E -i 'error|while |unable|invalid|not found' <<<"$out" | grep -v -i 'No policy specified' >&2; then
  echo "graal-kdc: une requête de kadmin.local a échoué" >&2; exit 1
fi
if (( PKINIT )); then pkinit_material; fi
unset ROOT master out
echo "graal-kdc: realm $REALM, $(cat "$DIR/count") principal(aux) en plus du krbtgt, PKINIT $( (( PKINIT )) && echo actif || echo inactif), ${#TRUSTS[@]} confiance(s)$( (( ${#TRUSTS[@]} )) && printf ' (%s)' "${TRUSTS[*]%%:*}"), écoute sur $PORT (tcp, udp)" >&2
exec krb5kdc -n -r "$REALM" -P "$DIR/krb5kdc.pid"
