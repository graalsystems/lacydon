#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — python, sous contrainte PSA restricted simulée.
#
#   runtime-images/python/smoke.sh [image]      (défaut : graal-rt-test/python:3.11)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). Toujours
# --cap-drop=ALL --security-opt=no-new-privileges. Le calcul tourne en --read-only
# avec des tmpfs sur HOME, /tmp et /workspace (emptyDir du pod, §2.6).
#
# Ce qui est vérifié : identité, tini en PID 1 et code de sortie rendu, curl ;
# une table Iceberg réellement ÉCRITE (deux commits) puis RELUE par pyiceberg dans
# un catalogue SQLite local sous /tmp ; un run MLflow (paramètre, métrique, modèle
# pyfunc journalisé puis rechargé et appelé) sur un magasin fichier sous /tmp ;
# l'installation HORS LIGNE d'une roue déposée dans /workspace/files (§3.1, N6) :
# `pip3 install --user` en rootfs figé, `pip3 install` nu en rootfs inscriptible
# (contrat du run.sh legacy).
#
# Dépendances hôte : docker.
set -euo pipefail

IMAGE="${1:-graal-rt-test/python:3.11}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777
    --tmpfs /workspace:rw,exec,nosuid,mode=1777)

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

cat > "$WORK/smoke.py" <<'EOF'
import base64, hashlib, os, subprocess, sys, zipfile

import boto3, pandas as pd, pyarrow as pa, s3fs  # noqa: F401  (imports du socle)
import mlflow, pyiceberg
from importlib.metadata import version

for dist in ("pandas", "pyarrow", "boto3", "s3fs", "pyiceberg", "mlflow-skinny", "sqlalchemy", "psycopg2-binary",
             "duckdb", "xlsxwriter", "pyiceberg-core"):
    print(f"version {dist}={version(dist)}")

# -- Connecteur SQL low-code (2026-10-02) : le dialecte PostgreSQL et son pilote se chargent, l'URL
#    se construit par URL.create (le code généré par le moteur) sans mot de passe dans une chaîne --
import psycopg2, sqlalchemy as sa  # noqa: E401
url = sa.engine.URL.create(drivername="postgresql+psycopg2", username="u", password="p", host="db.example", port=5432, database="d")
moteur = sa.create_engine(url)
assert moteur.dialect.driver == "psycopg2", moteur.dialect.driver
assert "p@" not in str(url), "le mot de passe ne doit pas apparaître dans str(url)"
print("ok sqlalchemy+psycopg2 :", moteur.dialect.name, moteur.dialect.driver, psycopg2.__libpq_version__)

# -- Iceberg : écrire puis relire une table (catalogue SQLite local sous /tmp) --
from pyiceberg.catalog.sql import SqlCatalog

os.makedirs("/tmp/iceberg", exist_ok=True)
cat = SqlCatalog("local", uri="sqlite:////tmp/iceberg/catalog.db",
                 warehouse="file:///tmp/iceberg/warehouse")
cat.create_namespace("smoke")
lot1 = pa.table({"id": pa.array([1, 2, 3], pa.int64()), "grp": ["a", "b", "a"]})
table = cat.create_table("smoke.t", schema=lot1.schema)
table.append(lot1)
table.append(pa.table({"id": pa.array([4], pa.int64()), "grp": ["b"]}))
relue = cat.load_table("smoke.t")
df = relue.scan().to_pandas()
sommes = df.groupby("grp")["id"].sum().to_dict()
print(f"iceberg lignes={len(df)}")
print(f"iceberg sommes={sommes['a']},{sommes['b']}")
print(f"iceberg snapshots={len(relue.history())}")
print(f"iceberg format={relue.format_version}")
assert len(df) == 4 and sommes == {"a": 4, "b": 6}

# -- Extraction en processus (2026-10-28) : table partitionnée par mois écrite par pyiceberg
#    (pyiceberg-core), agrégat décimal exact en DuckDB, xlsx en flux relu --
import datetime as dt, decimal, duckdb, xlsxwriter
from pyiceberg.partitioning import PartitionField, PartitionSpec
from pyiceberg.schema import Schema
from pyiceberg.transforms import MonthTransform
from pyiceberg.types import DateType, DecimalType, NestedField

ventes = pa.table({"jour": pa.array([dt.date(2025, 1, 31), dt.date(2025, 2, 1)], pa.date32()),
                   "ca": pa.array([decimal.Decimal("0.1000000001"), decimal.Decimal("0.2")], pa.decimal128(38, 10))})
schema_v = Schema(NestedField(1, "jour", DateType(), required=False),
                  NestedField(2, "ca", DecimalType(38, 10), required=False))
t_mois = cat.create_table("smoke.ventes", schema=schema_v,
                          partition_spec=PartitionSpec(PartitionField(1, 1000, MonthTransform(), "jour_month")))
t_mois.append(ventes)
lu_mois = cat.load_table("smoke.ventes").scan().to_arrow()
somme = duckdb.sql("SELECT CAST(sum(ca) AS VARCHAR) FROM lu_mois").fetchone()[0]
print(f"duckdb somme={somme} fichiers={len(list(t_mois.scan().plan_files()))}")
assert somme == "0.3000000001", somme
wb = xlsxwriter.Workbook("/tmp/smoke.xlsx", {"constant_memory": True, "use_zip64": True})
wb.add_worksheet("extraction").write_row(0, 0, ["CA", 0.3000000001])
wb.close()
with zipfile.ZipFile("/tmp/smoke.xlsx") as z:
    assert "xl/worksheets/sheet1.xml" in z.namelist()
print(f"xlsx octets={os.path.getsize('/tmp/smoke.xlsx')}")

# -- MLflow : run, métrique, modèle pyfunc journalisé puis rechargé --------------
import mlflow.pyfunc

# En production, le client parle à la façade MLflow de graal-api (MLFLOW_TRACKING_URI,
# L-I2). Ici, pas de serveur : magasin fichier local, qu'MLflow 3.16 refuse désormais
# sans cet opt-out explicite (le magasin SQLite exige le paquet `mlflow` complet).
os.environ["MLFLOW_ALLOW_FILE_STORE"] = "true"
mlflow.set_tracking_uri("file:///tmp/mlruns")
mlflow.set_experiment("smoke")


class Double(mlflow.pyfunc.PythonModel):
    def predict(self, context, model_input, params=None):
        return model_input * 2


with mlflow.start_run() as r:
    mlflow.log_param("p", "x")
    mlflow.log_metric("somme", float(sum(df["id"])))
    info = mlflow.pyfunc.log_model(name="double", python_model=Double(),
                                   pip_requirements=["mlflow-skinny"])
lu = mlflow.tracking.MlflowClient().get_run(r.info.run_id)
print(f"mlflow metrique={lu.data.metrics['somme']:g}")
pred = mlflow.pyfunc.load_model(info.model_uri).predict(pd.DataFrame({"x": [1, 2, 3]}))
print(f"mlflow prediction={','.join(str(v) for v in pred['x'])}")
assert lu.data.metrics["somme"] == 10.0 and list(pred["x"]) == [2, 4, 6]

# -- Roue déposée, installée hors ligne (§3.1, N6) ----------------------------
files = {
    "graal_smoke/__init__.py": b"def double(x):\n    return 2 * x\n",
    "graal_smoke-1.0.dist-info/METADATA": b"Metadata-Version: 2.1\nName: graal-smoke\nVersion: 1.0\n",
    "graal_smoke-1.0.dist-info/WHEEL": b"Wheel-Version: 1.0\nGenerator: smoke\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
}
record = []
for path, data in files.items():
    digest = base64.urlsafe_b64encode(hashlib.sha256(data).digest()).rstrip(b"=").decode()
    record.append(f"{path},sha256={digest},{len(data)}")
record.append("graal_smoke-1.0.dist-info/RECORD,,")
files["graal_smoke-1.0.dist-info/RECORD"] = ("\n".join(record) + "\n").encode()
os.makedirs("/workspace/files", exist_ok=True)
with zipfile.ZipFile("/workspace/files/graal_smoke-1.0-py3-none-any.whl", "w") as z:
    for path, data in files.items():
        z.writestr(path, data)

pip = [sys.executable, "-m", "pip", "install", "-q", "--no-index",
       "--find-links", "/workspace/files", "graal-smoke"]
if os.environ.get("SMOKE_PIP_USER") == "1":
    pip.insert(4, "--user")
subprocess.run(pip, check=True)
out = subprocess.run([sys.executable, "-c",
                      "import graal_smoke; print(graal_smoke.double(21), graal_smoke.__file__)"],
                     check=True, capture_output=True, text=True).stdout.split()
print(f"roue resultat={out[0]}")
print(f"roue chemin={out[1]}")
EOF
chmod 0644 "$WORK/smoke.py"
MNT=(-v "$WORK/smoke.py:/opt/smoke/smoke.py:ro")

echo "== $IMAGE"

# 1. Identité, PID 1, code de sortie, curl, rootfs ----------------------------
expect "id -u (défaut)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (défaut)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
set +e; run "$IMAGE" python3 -c 'import sys; sys.exit(4)'; rc=$?; set -e
expect "code de sortie rendu par tini" 4 "$rc"
v="$(run "$IMAGE" curl --version | head -1 | cut -d' ' -f2)"
if [ -n "$v" ]; then pass "curl présent ($v)"; else ko "curl absent"; fi
expect "/ non inscriptible (rootfs RW)" refuse \
  "$(run "$IMAGE" sh -c 'touch /x 2>/dev/null && echo ecrit || echo refuse')"

# 2. Calcul réel en rootfs figé (Iceberg, MLflow, roue hors ligne --user) -------
set +e
out="$(run "${RO[@]}" "${MNT[@]}" -e SMOKE_PIP_USER=1 "$IMAGE" python3 /opt/smoke/smoke.py 2>&1)"
rc=$?
set -e
printf '%s\n' "$out" | grep -E '^(version|iceberg|mlflow|roue) ' | sed 's/^/      /'
expect "smoke.py (rootfs RO) code" 0 "$rc"
[ "$rc" -eq 0 ] || printf '%s\n' "$out" | tail -30
get() { printf '%s\n' "$out" | sed -n "s/^$1=//p"; }
expect "iceberg : lignes relues" 4 "$(get 'iceberg lignes')"
expect "iceberg : sommes par groupe a,b" "4,6" "$(get 'iceberg sommes')"
expect "iceberg : snapshots (2 commits)" 2 "$(get 'iceberg snapshots')"
expect "mlflow : métrique relue" 10 "$(get 'mlflow metrique')"
expect "mlflow : modèle rechargé, prédiction" "2,4,6" "$(get 'mlflow prediction')"
expect "duckdb : somme décimale exacte (table partitionnée par mois)" "0.3000000001 fichiers=2" "$(get 'duckdb somme')"
expect "roue hors ligne --user : résultat" 42 "$(get 'roue resultat')"
case "$(get 'roue chemin')" in
  /home/graal/.local/*) pass "roue installée dans \$HOME/.local ($(get 'roue chemin'))" ;;
  *) ko "roue installée ailleurs : $(get 'roue chemin')" ;;
esac

# 3. Contrat legacy : `pip3 install` nu, rootfs inscriptible ---------------------
set +e
out="$(run "${MNT[@]}" "$IMAGE" python3 /opt/smoke/smoke.py 2>&1)"
rc=$?
set -e
expect "smoke.py (rootfs RW, pip nu) code" 0 "$rc"
[ "$rc" -eq 0 ] || printf '%s\n' "$out" | tail -30
case "$(get 'roue chemin')" in
  /usr/local/lib/python3.11/site-packages/*) pass "pip nu -> site-packages ($(get 'roue chemin'))" ;;
  *) ko "pip nu : chemin inattendu $(get 'roue chemin')" ;;
esac

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
