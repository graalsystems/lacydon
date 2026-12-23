#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal-kdc.sh: builds the KDC database in memory, then replaces the process with krb5kdc.
#
# Inputs:
#   GRAAL_KDC_REALM        the realm (uppercase letters, digits, dots, hyphens)
#   GRAAL_KDC_PRINCIPALS   "name:kvno" or "name:kvno:sso" separated by spaces (name without realm;
#                          e.g. run/<project>:1 hive/hms.ns.svc:2 alice:1:sso)
#   GRAAL_KDC_PKINIT       1: PKINIT active (lot KG2a); any other value or absent: inactive
#   GRAAL_KDC_TRUSTS       inter-realm trusts (lot KG3): "PARTNER:in:kvno" or "PARTNER:in:kvno:previous"
#                          separated by spaces, 5 at most; "in" = the principals of the PARTNER (the
#                          customer's AD) get tickets for the services of THIS realm
#                          (krbtgt/REALM@PARTNER); "previous" = kvno - 1, whose key is KEPT (rotation
#                          without interruption: the AD encrypts with the old password until its
#                          administrator has set the new one). "out" and "both" (this realm towards the
#                          partner) are REFUSED: unprovable against Samba AD 4.20.6 (PAC required), no
#                          outgoing krbtgt.
#                          e.g. AD.ACME.FR:in:1  AD.ACME.FR:in:3:2
#   GRAAL_KDC_USER_MAXLIFE the MAXIMUM lifetime of a user ticket (sso principal): "<n>m" or "<n>h",
#                          from 5 min to 10 h (max_life of the realm); absent: 8h (review of DK1,
#                          2026-12-06; graal-api only sets it if it differs from 8 h). A TGT issued before
#                          a revocation serves until it ends.
#   GRAAL_KDC_ROOT_FILE    the root key, 64 hex (default /etc/graal-kdc/root)
#   GRAAL_KDC_PORT         the listening port (default 8888)
#   GRAAL_KDC_DIR          the working directory, in memory (default /var/lib/graal-kdc)
#
# Derivation (graal-api does EXACTLY the same, KdcKeys.java):
#   secret(info) = hex(HMAC-SHA256(key = root, message = "graal-kdc/v1|" + info))
#   master key    = secret("master|" + REALM)
#   krbtgt        = secret("principal|krbtgt/REALM@REALM|1")
#   principal     = secret("principal|" + nom + "@" + REALM + "|" + kvno)
#   trust         = secret("trust|" + REALM + "|" + PARTNER + "|" + kvno)  (lot KG3: the trust PASSWORD
#                   that the partner's administrator sets in their AD; default MIT salt of the krbtgt, AES only)
# The secrets go through stdin of kadmin.local and kdb5_util (never through argv), except the root key that
# openssl receives.
#
# "sso" principal (user, ticket by PKINIT only, KdcPkinit.java): created WITHOUT a key (-nokey), so no
# password opens it; pre-authentication required, tickets of GRAAL_KDC_USER_MAXLIFE at most (8 h by
# default), never renewable. The kvno there only serves the identity of the entry. Refused if PKINIT is
# inactive.
#
# PKINIT (GRAAL_KDC_PKINIT=1): derived from the root key, computed HERE at startup, nothing more in the Secret:
#   scalar(info) = secret(info) read as a 256-bit integer, reduced modulo n (order of P-256), non-zero
#   authority key = scalar("pkinit-ca|" + REALM)     KDC key = scalar("pkinit-kdc|" + REALM)
#   authority: subject O=graal, OU=REALM, CN=graal-kdc PKINIT CA, CA:TRUE, from 2026-01-01 to 9999-12-31
#   KDC      : EKU id-pkinit-KPKdc, SAN krbtgt/REALM@REALM (KRB5PrincipalName), signed by the authority,
#              same dates
# graal-api computes the same authority (same subject, key, key identifier) and signs the user certificates;
# the authority key is erased here as soon as the KDC certificate is signed. No CRL: a user certificate lives
# 5 minutes. A non-"sso" principal refuses every certificate (pkinit_cert_match impossible to satisfy).
#
# Trusts (lot KG3, GRAAL_KDC_TRUSTS): the inter-realm krbtgts are created HERE, never by
# GRAAL_KDC_PRINCIPALS (which still refuses krbtgt*). The KDC never talks to the partner (no network
# egress): the trust is only a shared key, in a single direction (the partner towards this realm: no
# krbtgt/PARTNER@REALM exists here; a leak of the root key gives nothing in the AD AS LONG AS the AD
# does not itself have a trust in the other direction with the same password).
# MIT refuses on its own an inter-realm TGT whose client claims to be from THIS realm (check_tgs_lineage,
# "INVALID LINEAGE"): a partner forges neither run/… nor alice@REALM. [capaths] of the KDC: PARTNER = { REALM = . }, a
# client of the PARTNER comes directly; a client of ANOTHER realm (child domain of a forest) has no entry
# and MIT falls back on the HIERARCHICAL path: its transit through the partner may go through. Services see
# x@<origin realm>, never x@REALM: their auth_to_local must anchor exactly @PARTNER (KG3 review no. 3).
set -euo pipefail
umask 077
export LC_ALL=C

REALM="${GRAAL_KDC_REALM:?GRAAL_KDC_REALM absent}"
PORT="${GRAAL_KDC_PORT:-8888}"
DIR="${GRAAL_KDC_DIR:-/var/lib/graal-kdc}"
ROOT_FILE="${GRAAL_KDC_ROOT_FILE:-/etc/graal-kdc/root}"

[[ "$REALM" =~ ^[A-Z0-9][A-Z0-9.-]{0,62}$ ]] || { echo "graal-kdc: realm invalid" >&2; exit 2; }
[[ "$PORT" =~ ^[0-9]{2,5}$ ]] || { echo "graal-kdc: port invalid" >&2; exit 2; }
ROOT="$(tr -d '\n\r ' < "$ROOT_FILE")"
[[ "$ROOT" =~ ^[0-9a-f]{64}$ ]] || { echo "graal-kdc: invalid root key (64 hex expected) in $ROOT_FILE" >&2; exit 2; }
PKINIT=0
if [[ "${GRAAL_KDC_PKINIT:-}" == 1 ]]; then PKINIT=1; fi
# The maximum duration of user tickets: in whole minutes or hours, from 5 min to 10 h; any other value
# stops the startup (code 2), like a refused principal.
USER_MAXLIFE="${GRAAL_KDC_USER_MAXLIFE:-8h}"
if [[ "$USER_MAXLIFE" =~ ^([1-9][0-9]{0,2})m$ ]]; then
  (( BASH_REMATCH[1] >= 5 && BASH_REMATCH[1] <= 600 )) || { echo "graal-kdc: GRAAL_KDC_USER_MAXLIFE outside 5m..10h" >&2; exit 2; }
elif [[ "$USER_MAXLIFE" =~ ^([1-9][0-9]?)h$ ]]; then
  (( BASH_REMATCH[1] <= 10 )) || { echo "graal-kdc: GRAAL_KDC_USER_MAXLIFE outside 5m..10h" >&2; exit 2; }
else
  echo "graal-kdc: invalid GRAAL_KDC_USER_MAXLIFE (expected <n>m or <n>h)" >&2; exit 2
fi

# The trusts (lot KG3), reread BEFORE anything: a refused entry stops the startup (code 2), like a principal.
TRUSTS=()
CAPATHS=""
seen=" "
for entry in ${GRAAL_KDC_TRUSTS:-}; do
  IFS=: read -r partner direction kvno previous extra <<<"$entry"
  # The partner: uppercase DNS labels (no empty label, no hyphen at the edge of a label), 63 characters at
  # most; never this realm, never a graal realm (GRAAL, *.GRAAL: no trust between two managed KDCs).
  if [[ ! "$partner" =~ ^[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?(\.[A-Z0-9]([A-Z0-9-]*[A-Z0-9])?)*$ ]] || (( ${#partner} > 63 )) \
     || [[ "$partner" == GRAAL || "$partner" == *.GRAAL ]] || [[ "$partner" == "$REALM" ]] || [[ "$seen" == *" $partner "* ]] \
     || [[ "$direction" != in ]] || [[ ! "$kvno" =~ ^[1-9][0-9]{0,5}$ ]] || [[ -n "$extra" ]] || [[ "$entry" == *: ]] \
     || { [[ -n "$previous" ]] && [[ "$previous" != "$((kvno - 1))" ]]; } || [[ "$previous" == 0 ]]; then
    echo "graal-kdc: trust refused: $entry" >&2; exit 2
  fi
  if (( ${#TRUSTS[@]} >= 5 )); then echo "graal-kdc: trust refused: more than 5 trusts" >&2; exit 2; fi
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

# --- PKINIT: 256-bit arithmetic in bash (32-bit slices), with no other tool than bash
# ------------------------------
P256_N=ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551
# sub256 a b: a - b, two 64-hex numbers with a >= b.
sub256() {
  local out="" borrow=0 i d
  for ((i = 56; i >= 0; i -= 8)); do
    d=$(( 16#${1:i:8} - 16#${2:i:8} - borrow ))
    if (( d < 0 )); then d=$(( d + 4294967296 )); borrow=1; else borrow=0; fi
    out="$(printf '%08x' "$d")$out"
  done
  printf '%s\n' "$out"
}
# reduce256 v: v mod n, v < 2^256 < 2n hence one subtraction at most; empty if the result is zero (impossible in
# practice: probability 2^-256).
reduce256() {
  local v="$1"
  [[ ! "$v" < "$P256_N" ]] && v="$(sub256 "$v" "$P256_N")"
  [[ "$v" =~ ^0+$ ]] && return 1
  printf '%s\n' "$v"
}
# ec_key scalar file: the P-256 private key of this scalar (ECPrivateKey of RFC 5915, built by openssl
# asn1parse; openssl ec computes its public key). The scalar goes through an in-memory file, never through argv.
ec_key() {
  local cnf="$PKI/key.cnf" der="$PKI/key.der"
  printf 'asn1=SEQUENCE:k\n[k]\nversion=INTEGER:1\nd=FORMAT:HEX,OCTETSTRING:%s\ncurve=EXP:0,OID:prime256v1\n' "$1" > "$cnf"
  openssl asn1parse -genconf "$cnf" -out "$der" >/dev/null
  rm -f "$cnf"
  openssl ec -inform DER -in "$der" -out "$2" 2>/dev/null
  rm -f "$der"
}
# The PKINIT material, in $PKI: ca.crt (the anchor), kdc.crt and kdc.key; the authority key is erased at
# the end.
pkinit_material() {
  local scalar subject="/O=graal/OU=$REALM" dates=(-startdate 20260101000000Z -enddate 99991231235959Z) log="$PKI/openssl.log"
  mkdir -p "$PKI/issued"
  scalar="$(reduce256 "$(secret "pkinit-ca|$REALM")")" || { echo "graal-kdc: zero scalar (authority)" >&2; exit 1; }
  ec_key "$scalar" "$PKI/ca.key"
  scalar="$(reduce256 "$(secret "pkinit-kdc|$REALM")")" || { echo "graal-kdc: null scalar (KDC)" >&2; exit 1; }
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
    cat "$log" >&2; echo "graal-kdc: the PKINIT material could not be built" >&2; exit 1
  fi
  rm -rf "$PKI/ca.key" "$PKI"/*.csr "$PKI"/index.txt* "$PKI"/serial* "$PKI/issued" "$PKI/openssl.cnf" "$log"
}

export KRB5_KDC_PROFILE="$DIR/kdc.conf" KRB5_CONFIG="$DIR/krb5.conf"
rm -rf "${DIR:?}"/*
PKI="$DIR/pkinit"
PKINIT_CONF=""
if (( PKINIT )); then
  # No CRL (a user certificate lives 5 minutes), no UPN, EKU id-pkinit-KPClientAuth required from the client.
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
# kdb5_util reads the master key from the keyboard, twice (stdin when it is not a terminal).
printf '%s\n%s\n' "$master" "$master" | kdb5_util -r "$REALM" create -s >/dev/null

# The kadmin.local queries, through stdin: the krbtgt with derived key (kvno 1), then each principal.
script="$DIR/requests"
{
  printf 'cpw -pw %s krbtgt/%s@%s\n' "$(secret "principal|krbtgt/$REALM@$REALM|1")" "$REALM" "$REALM"
  printf 'modprinc -kvno 1 krbtgt/%s@%s\n' "$REALM" "$REALM"
  count=0
  for entry in ${GRAAL_KDC_PRINCIPALS:-}; do
    # name:kvno or name:kvno:sso; a fourth field, or a third one other than sso, is refused.
    IFS=: read -r name kvno kind extra <<<"$entry"
    if [[ ! "$name" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)?$ ]] || [[ ! "$kvno" =~ ^[1-9][0-9]{0,5}$ ]] \
       || [[ -n "$extra" ]] || [[ -n "$kind" && "$kind" != sso ]] || [[ "$entry" == *: ]] \
       || [[ "$name" == krbtgt* || "$name" == K/M || "$name" == kadmin* || "$name" == kiprop* ]]; then
      echo "graal-kdc: principal refused: $entry" >&2; exit 2
    fi
    if [[ "$kind" == sso ]]; then
      (( PKINIT )) || { echo "graal-kdc: sso principal without PKINIT (GRAAL_KDC_PKINIT=1): $entry" >&2; exit 2; }
      # Without a key: no password opens it; only PKINIT issues its TGT, of GRAAL_KDC_USER_MAXLIFE (8 h) at most,
      # never renewable.
      printf 'addprinc -nokey +requires_preauth -allow_renewable -maxlife %s -maxrenewlife 0 %s@%s\n' "$USER_MAXLIFE" "$name" "$REALM"
    else
      printf 'addprinc -pw %s +requires_preauth %s@%s\n' "$(secret "principal|$name@$REALM|$kvno")" "$name" "$REALM"
      printf 'modprinc -kvno %s %s@%s\n' "$kvno" "$name" "$REALM"
      # PKINIT active: a run or service principal accepts NO certificate (expression never satisfied).
      if (( PKINIT )); then printf 'setstr %s@%s pkinit_cert_match <SUBJECT>a^\n' "$name" "$REALM"; fi
    fi
    count=$((count + 1))
  done
  echo "$count" > "$DIR/count"
  # The incoming inter-realm krbtgts (lot KG3): krbtgt/REALM@PARTNER, default MIT salt (PARTNER + "krbtgt" +
  # REALM, the same as the AD), AES only (supported_enctypes of the realm). With a previous one: the key of
  # kvno - 1 first, then "cpw -keepold" to kvno (cpw adds 1); both decrypt; the kvno of the AD's ticket chooses.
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
out="$(kadmin.local -r "$REALM" < "$script" 2>&1)" || { echo "graal-kdc: kadmin.local failed" >&2; exit 1; }
rm -f "$script"
# kadmin.local continues after a refused query: its output is read back (never the passwords, which are not
# in it).
if grep -E -i 'error|while |unable|invalid|not found' <<<"$out" | grep -v -i 'No policy specified' >&2; then
  echo "graal-kdc: a kadmin.local query failed" >&2; exit 1
fi
if (( PKINIT )); then pkinit_material; fi
unset ROOT master out
echo "graal-kdc: realm $REALM, $(cat "$DIR/count") principal(s) besides the krbtgt, PKINIT $( (( PKINIT )) && echo active || echo inactive), ${#TRUSTS[@]} trust(s)$( (( ${#TRUSTS[@]} )) && printf ' (%s)' "${TRUSTS[*]%%:*}"), listening on $PORT (tcp, udp)" >&2
exec krb5kdc -n -r "$REALM" -P "$DIR/krb5kdc.pid"
