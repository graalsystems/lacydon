#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Un Ceph RGW 20.2.4 (Tentacle, la version du RGW de `data`) en CONTENEUR, avec STS, pour le POC de
# l'ADR 0084 — le risque n° 1 du POC est un comportement du RGW, SeaweedFS ne le dit pas.
#
#   dev/k3d/lakekeeper/rgw.sh            # démarre (ou reprend) le RGW, compte de l'entrepôt, rôle STS
#   dev/k3d/lakekeeper/rgw.sh --k3d      # + le branche au réseau du cluster k3d `graal` (POC sur k3d)
#   dev/k3d/lakekeeper/rgw.sh --down     # supprime le conteneur et son réseau
#
# ┌─ COMMENT, SANS CEPHADM NI DISQUE ───────────────────────────────────────────────────────────────┐
# │ L'image quay.io/ceph/ceph:v20.2.4 porte radosgw, ceph-mon, ceph-osd, mais plus le script `demo`. │
# │ On reprend celui de quay.io/ceph/demo:latest-squid (le même qui a servi aux mesures RGW 19.2 de   │
# │ l'ADR 0029), monté en lecture seule : un MON, un MGR, un OSD bluestore sur fichier, un RGW beast. │
# │ Pools ramenés à une copie (un seul OSD). STS : rgw_s3_auth_use_sts + rgw_sts_key, puis radosgw   │
# │ relancé (la configuration n'est lue qu'au démarrage).                                           │
# └──────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Les clés du compte de l'ENTREPÔT (`graal-lakekeeper-poc`, en qui le rôle `graal-iceberg-tenant` a
# confiance) sont TIRÉES au premier démarrage et gardées dans dev/data/rgw-poc/keys.env (gitignoré,
# chmod 600) : `. dev/data/rgw-poc/keys.env` donne POC_S3_ACCESS_KEY / POC_S3_SECRET_KEY.
#
# Mesuré le 2026-10-19 avec ce conteneur (dev/k3d/lakekeeper/politique-session-rgw.py) : la politique
# de session de Lakekeeper (objets de la TABLE seuls) laisse passer un envoi multipart de 100 Mo sur
# 20.2.4 (18/18) et le REFUSE sur 19.2.0 (CreateMultipartUpload 403, 16/18) — le risque n° 1 du POC
# est levé par la version, pas par la configuration.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

NAME=graal-rgw-poc
NET=graal-rgw-poc
SUBNET=10.231.77.0/24
IP=10.231.77.10
IMAGE="quay.io/ceph/ceph:v20.2.4"
DEMO_IMAGE="quay.io/ceph/demo:latest-squid"
PORT="$(setting GRAAL_RGW_POC_PORT 7480)"
DATA="$REPO_ROOT/dev/data/rgw-poc"
BUCKET=graal-iceberg
ROLE=graal-iceberg-tenant
USER_ID=graal-lakekeeper-poc

need docker openssl

ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

down() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
  ok "RGW du POC supprimé (les clés restent dans $DATA/keys.env)"
}

keys() {
  mkdir -p "$DATA"
  if [ ! -s "$DATA/keys.env" ]; then
    umask 077
    local ak sk sts
    ak="POC$(openssl rand -hex 8 | tr a-f A-F)"
    sk="$(openssl rand -hex 20)"
    sts="$(openssl rand -hex 8)"
    {
      echo "POC_S3_ACCESS_KEY=${ak}"
      echo "POC_S3_SECRET_KEY=${sk}"
      echo "POC_RGW_STS_KEY=${sts}"
    } > "$DATA/keys.env"
  fi
  # shellcheck disable=SC1091
  . "$DATA/keys.env"
}

demo_scripts() {
  [ -x "$DATA/ceph-container/bin/demo" ] && return 0
  docker image inspect "$DEMO_IMAGE" >/dev/null 2>&1 || docker pull -q "$DEMO_IMAGE" >/dev/null
  local cid
  cid="$(docker create "$DEMO_IMAGE")"
  docker cp "$cid:/opt/ceph-container" "$DATA/ceph-container" >/dev/null
  docker rm "$cid" >/dev/null
}

start() {
  keys
  demo_scripts
  if docker ps --format '{{.Names}}' | grep -qx "$NAME"; then
    ok "RGW $NAME déjà démarré"
  else
    docker network inspect "$NET" >/dev/null 2>&1 || docker network create --subnet "$SUBNET" "$NET" >/dev/null
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    docker image inspect "$IMAGE" >/dev/null 2>&1 || docker pull -q "$IMAGE" >/dev/null
    log "démarrage de Ceph $IMAGE (MON, MGR, OSD sur fichier, RGW) — ~1 min"
    docker run -d --name "$NAME" --hostname rgwpoc --network "$NET" --ip "$IP" -p "127.0.0.1:$PORT:7480" \
      -v "$DATA/ceph-container:/opt/ceph-container:ro" \
      -e MON_IP="$IP" -e CEPH_PUBLIC_NETWORK="$SUBNET" -e DEMO_DAEMONS=osd,rgw -e RGW_FRONTEND_PORT=7480 \
      --memory 3g --entrypoint bash "$IMAGE" \
      -c 'touch /root/.s3cfg; /opt/ceph-container/bin/demo > /var/log/demo.log 2>&1; echo DEMO_RC=$? >> /var/log/demo.log; sleep infinity' >/dev/null
    local i
    for i in $(seq 1 60); do
      docker exec "$NAME" ceph -s >/dev/null 2>&1 && docker exec "$NAME" pgrep -x radosgw >/dev/null 2>&1 && break
      sleep 3
    done
  fi
  # Une copie par pool (un seul OSD), STS, radosgw relancé pour lire sa configuration.
  docker exec -e STS="$POC_RGW_STS_KEY" "$NAME" bash -c '
    set -e
    ceph config set global mon_allow_pool_size_one true
    for p in $(ceph osd pool ls); do ceph osd pool set "$p" size 1 --yes-i-really-mean-it >/dev/null 2>&1; done
    ceph config set global osd_pool_default_size 1
    cur="$(ceph config get client.rgw.rgwpoc rgw_sts_key || true)"
    if [ "$cur" != "$STS" ] || [ "$(ceph config get client.rgw.rgwpoc rgw_s3_auth_use_sts)" != "true" ]; then
      ceph config set client.rgw.rgwpoc rgw_s3_auth_use_sts true
      ceph config set client.rgw.rgwpoc rgw_sts_key "$STS"
      pkill -x radosgw || true
      for i in $(seq 1 20); do pgrep -x radosgw >/dev/null || break; sleep 1; done
      pkill -9 -x radosgw || true
      nohup radosgw --cluster ceph --setuser ceph --setgroup ceph --default-log-to-stderr=true --err-to-stderr=true \
        --default-log-to-file=false -n client.rgw.rgwpoc -k /var/lib/ceph/radosgw/ceph-rgw.rgwpoc/keyring > /var/log/rgw.log 2>&1 &
      sleep 5
    fi'
  docker exec -e AK="$POC_S3_ACCESS_KEY" -e SK="$POC_S3_SECRET_KEY" -e U="$USER_ID" -e R="$ROLE" -e B="$BUCKET" "$NAME" bash -c '
    radosgw-admin user info --uid="$U" >/dev/null 2>&1 \
      || radosgw-admin user create --uid="$U" --display-name="compte de l entrepot (POC ADR 0084)" --access-key="$AK" --secret-key="$SK" >/dev/null
    radosgw-admin role get --role-name="$R" >/dev/null 2>&1 \
      || radosgw-admin role create --role-name="$R" --assume-role-policy-doc="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam:::user/$U\"]},\"Action\":[\"sts:AssumeRole\"]}]}" >/dev/null
    radosgw-admin role-policy put --role-name="$R" --policy-name=bucket --policy-doc="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":[\"arn:aws:s3:::$B\",\"arn:aws:s3:::$B/*\"]}]}" >/dev/null'
  local code
  code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/" || true)"
  [ "$code" = 200 ] || die "RGW injoignable sur 127.0.0.1:$PORT (HTTP $code) — docker logs $NAME ; docker exec $NAME tail /var/log/demo.log"
  # Le bucket de l'entrepôt, propriété du compte de l'entrepôt (comme `graal-trino-dev` sur `data`), et la
  # politique du bucket que graal-api pose (TenantS3Isolation#bucketPolicy : copies, ACL non privées, grants).
  local sig=(--aws-sigv4 "aws:amz:us-east-1:s3" --user "${POC_S3_ACCESS_KEY}:${POC_S3_SECRET_KEY}")
  code="$(curl -s -o /dev/null -w '%{http_code}' "${sig[@]}" -X PUT "http://127.0.0.1:$PORT/$BUCKET")"
  case "$code" in 200|409) ;; *) die "création du bucket $BUCKET : HTTP $code" ;; esac
  local objects="arn:aws:s3:::$BUCKET/*" policy grant
  policy='{"Version":"2012-10-17","Statement":['
  policy+='{"Sid":"GraalDenyCopy","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-copy-source":"*"}}},'
  policy+='{"Sid":"GraalDenyCannedAcl","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-acl":["public-*","authenticated-read","aws-exec-read","bucket-owner-*","log-delivery-write"]}}},'
  for grant in read write read-acp write-acp full-control; do
    policy+='{"Sid":"GraalDenyGrant'"${grant//-/}"'","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-grant-'"$grant"'":"*"}}},'
  done
  policy+='{"Sid":"GraalDenyObjectAcl","Effect":"Deny","Principal":"*","Action":["s3:PutObjectAcl","s3:PutObjectVersionAcl"],"Resource":"'"$objects"'"}]}'
  # `--data` enverrait `Content-Type: application/x-www-form-urlencoded`, et le RGW répond alors 403
  # AccessDenied (mesuré sur 20.2.4) : le type JSON est OBLIGATOIRE.
  code="$(curl -s -o /dev/null -w '%{http_code}' "${sig[@]}" -H "Content-Type: application/json" -X PUT --data-binary "$policy" "http://127.0.0.1:$PORT/$BUCKET?policy")"
  case "$code" in 200|204) ;; *) die "politique du bucket $BUCKET : HTTP $code" ;; esac
  ok "RGW $(docker exec "$NAME" ceph --version | awk '{print $3}') : http://127.0.0.1:$PORT (hôte), http://$IP:7480 (réseau $NET), STS actif, rôle arn:aws:iam:::role/$ROLE, compte $USER_ID"
}

k3d_net() {
  local net="k3d-$K3D_CLUSTER"
  docker network inspect "$net" >/dev/null 2>&1 || die "réseau $net absent : cluster k3d non créé (dev/k3d/up.sh)"
  docker inspect "$NAME" -f "{{with index .NetworkSettings.Networks \"$net\"}}{{.IPAddress}}{{end}}" | grep -q . \
    || docker network connect "$net" "$NAME"
  local ip
  ip="$(docker inspect "$NAME" -f "{{with index .NetworkSettings.Networks \"$net\"}}{{.IPAddress}}{{end}}")"
  ok "RGW joignable depuis les pods k3d : http://$ip:7480"
  printf '%s\n' "$ip" > "$DATA/k3d-ip"
}

case "${1:-}" in
  --down) down ;;
  --k3d) start; k3d_net ;;
  "") start ;;
  *) die "usage : $0 [--k3d|--down]" ;;
esac
