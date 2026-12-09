# SPDX-License-Identifier: Apache-2.0
"""Calcul LMS indépendant (CDC 2000 + BMI étendu 2022) pour vérifier la sortie de graal-sas."""
import math, sys
import pandas as pd
from statistics import NormalDist
N = NormalDist()
ref = pd.read_csv(sys.argv[1]); ref.columns = [c.strip().lower() for c in ref.columns]
out = pd.read_parquet(sys.argv[2]); out.columns = [c.lower() for c in out.columns]
age = ref[ref.denom == "age"]
def interp(sex, agemos, p):
    cat = 0 if agemos < 0.5 else int(agemos + 0.5) - 0.5
    r = age[(age.sex == sex) & (age._agecat == cat)].iloc[0]
    d = (agemos - r._agemos1) / (r._agemos2 - r._agemos1)
    return [r[f"_{x}{p}1"] + d * (r[f"_{x}{p}2"] - r[f"_{x}{p}1"]) for x in "lms"]
def z(v, L, M, S):
    return ((v / M) ** L - 1) / (L * S) if abs(L) >= 0.01 else math.log(v / M) / S
worst = 0
n = 0
for _, o in out.iterrows():
    if o.agemos < 24:
        continue
    L, M, S = interp(o.sex, o.agemos, "bmi")
    bz = z(o.bmi, L, M, S); bp = N.cdf(bz) * 100
    if bp > 95:
        bmi95 = M * (1 + L * S * N.inv_cdf(0.95)) ** (1 / L); agey = o.agemos / 12
        sigma = 0.3728 + 0.5196 * agey - 0.0091 * agey ** 2 if o.sex == 1 else 0.8334 + 0.3712 * agey - 0.0011 * agey ** 2
        bp = 90 + 10 * N.cdf((o.bmi - bmi95) / sigma); bz = N.inv_cdf(bp / 100)
    hz = z(o.height, *interp(o.sex, o.agemos, "ht")); wz = z(o.weight, *interp(o.sex, o.agemos, "wt"))
    for name, mine, theirs in (("bmiz", bz, o.bmiz), ("bmipct", bp, o.bmipct), ("haz", hz, o.haz), ("waz", wz, o.waz)):
        worst = max(worst, abs(mine - theirs))
        n += 1
        if n <= 8: print(f"id={int(o.get('id', o.get('seqn')))} {name:7s} indépendant={mine:.9f} graal-sas={theirs:.9f}")
print("valeurs comparées", n, "écart max", worst); sys.exit(0 if worst < 1e-9 else 1)
