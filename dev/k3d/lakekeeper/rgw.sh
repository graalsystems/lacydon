#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# A Ceph RGW 20.2.4 (Tentacle, the version of the `data` RGW) in a CONTAINER, with STS, for the POC of
# ADR 0084: risk no. 1 of the POC is a behavior of the RGW, which SeaweedFS does not tell.
#
#   dev/k3d/lakekeeper/rgw.sh            # starts (or resumes) the RGW, warehouse account, STS role
#   dev/k3d/lakekeeper/rgw.sh --k3d      # + plugs it into the network of the k3d `graal` cluster (POC on k3d)
#   dev/k3d/lakekeeper/rgw.sh --down     # deletes the container and its network
#
# ┌─ HOW, WITHOUT CEPHADM OR DISK ───────────────────────────────────────────────────────────────────┐
# │ The quay.io/ceph/ceph:v20.2.4 image carries radosgw, ceph-mon, ceph-osd, but no more `demo`      │
# │ script. We reuse that of quay.io/ceph/demo:latest-squid (the same one used for the RGW 19.2      │
# │ measurements of ADR 0029), mounted read-only: one MON, one MGR, one bluestore OSD on a file, one │
# │ RGW beast. Pools reduced to one copy (a single OSD). STS: rgw_s3_auth_use_sts + rgw_sts_key,     │
# │ then radosgw restarted (the configuration is only read at startup).                              │
# └──────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# The keys of the WAREHOUSE account (`graal-lakekeeper-poc`, which the `graal-iceberg-tenant` role
# trusts) are DRAWN at the first start and kept in dev/data/rgw-poc/keys.env (gitignored,
# chmod 600): `. dev/data/rgw-poc/keys.env` gives POC_S3_ACCESS_KEY / POC_S3_SECRET_KEY.
#
# Measured on 2026-10-19 with this container (dev/k3d/lakekeeper/rgw-session-policy.py): Lakekeeper's
# session policy (objects of the TABLE only) lets a 100 MB multipart upload through on
# 20.2.4 (18/18) and REFUSES it on 19.2.0 (CreateMultipartUpload 403, 16/18): risk no. 1 of the POC
# is lifted by the version, not by the configuration.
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
  ok "POC RGW deleted (the keys stay in $DATA/keys.env)"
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
    ok "RGW $NAME already started"
  else
    docker network inspect "$NET" >/dev/null 2>&1 || docker network create --subnet "$SUBNET" "$NET" >/dev/null
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    docker image inspect "$IMAGE" >/dev/null 2>&1 || docker pull -q "$IMAGE" >/dev/null
    log "starting Ceph $IMAGE (MON, MGR, OSD on a file, RGW) — ~1 min"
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
  # One copy per pool (a single OSD), STS, radosgw restarted to read its configuration.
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
      || radosgw-admin user create --uid="$U" --display-name="warehouse account (POC ADR 0084)" --access-key="$AK" --secret-key="$SK" >/dev/null
    radosgw-admin role get --role-name="$R" >/dev/null 2>&1 \
      || radosgw-admin role create --role-name="$R" --assume-role-policy-doc="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"arn:aws:iam:::user/$U\"]},\"Action\":[\"sts:AssumeRole\"]}]}" >/dev/null
    radosgw-admin role-policy put --role-name="$R" --policy-name=bucket --policy-doc="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":[\"arn:aws:s3:::$B\",\"arn:aws:s3:::$B/*\"]}]}" >/dev/null'
  local code
  code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/" || true)"
  [ "$code" = 200 ] || die "RGW unreachable on 127.0.0.1:$PORT (HTTP $code) — docker logs $NAME ; docker exec $NAME tail /var/log/demo.log"
  # The warehouse bucket, owned by the warehouse account (like `graal-trino-dev` on `data`), and the
  # bucket policy graal-api sets (TenantS3Isolation#bucketPolicy: copies, non-private ACLs, grants).
  local sig=(--aws-sigv4 "aws:amz:us-east-1:s3" --user "${POC_S3_ACCESS_KEY}:${POC_S3_SECRET_KEY}")
  code="$(curl -s -o /dev/null -w '%{http_code}' "${sig[@]}" -X PUT "http://127.0.0.1:$PORT/$BUCKET")"
  case "$code" in 200|409) ;; *) die "creation of bucket $BUCKET: HTTP $code" ;; esac
  local objects="arn:aws:s3:::$BUCKET/*" policy grant
  policy='{"Version":"2012-10-17","Statement":['
  policy+='{"Sid":"GraalDenyCopy","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-copy-source":"*"}}},'
  policy+='{"Sid":"GraalDenyCannedAcl","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-acl":["public-*","authenticated-read","aws-exec-read","bucket-owner-*","log-delivery-write"]}}},'
  for grant in read write read-acp write-acp full-control; do
    policy+='{"Sid":"GraalDenyGrant'"${grant//-/}"'","Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"'"$objects"'","Condition":{"StringLike":{"s3:x-amz-grant-'"$grant"'":"*"}}},'
  done
  policy+='{"Sid":"GraalDenyObjectAcl","Effect":"Deny","Principal":"*","Action":["s3:PutObjectAcl","s3:PutObjectVersionAcl"],"Resource":"'"$objects"'"}]}'
  # `--data` would send `Content-Type: application/x-www-form-urlencoded`, and the RGW then answers 403
  # AccessDenied (measured on 20.2.4): the JSON type is MANDATORY.
  code="$(curl -s -o /dev/null -w '%{http_code}' "${sig[@]}" -H "Content-Type: application/json" -X PUT --data-binary "$policy" "http://127.0.0.1:$PORT/$BUCKET?policy")"
  case "$code" in 200|204) ;; *) die "policy of bucket $BUCKET: HTTP $code" ;; esac
  ok "RGW $(docker exec "$NAME" ceph --version | awk '{print $3}'): http://127.0.0.1:$PORT (host), http://$IP:7480 (network $NET), STS active, role arn:aws:iam:::role/$ROLE, account $USER_ID"
}

k3d_net() {
  local net="k3d-$K3D_CLUSTER"
  docker network inspect "$net" >/dev/null 2>&1 || die "network $net missing: k3d cluster not created (dev/k3d/up.sh)"
  docker inspect "$NAME" -f "{{with index .NetworkSettings.Networks \"$net\"}}{{.IPAddress}}{{end}}" | grep -q . \
    || docker network connect "$net" "$NAME"
  local ip
  ip="$(docker inspect "$NAME" -f "{{with index .NetworkSettings.Networks \"$net\"}}{{.IPAddress}}{{end}}")"
  ok "RGW reachable from the k3d pods: http://$ip:7480"
  printf '%s\n' "$ip" > "$DATA/k3d-ip"
}

case "${1:-}" in
  --down) down ;;
  --k3d) start; k3d_net ;;
  "") start ;;
  *) die "usage : $0 [--k3d|--down]" ;;
esac
