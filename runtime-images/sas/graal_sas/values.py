# SPDX-License-Identifier: Apache-2.0
"""Les valeurs SAS : numérique = double (valeur manquante = NaN), caractère = chaîne SANS les blancs de
fin (la longueur de la variable est portée par sa métadonnée, et rétablie là où SAS la voit :
concaténation, LENGTHC). Dates : jours depuis le 1960-01-01 ; date-heure : secondes depuis
1960-01-01 00:00:00."""

import datetime as _dt
import math

MISSING = float("nan")
EPOCH = _dt.date(1960, 1, 1)
EPOCH_DT = _dt.datetime(1960, 1, 1)
MONTHS = ["JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"]
MONTH_NAMES = ["January", "February", "March", "April", "May", "June", "July", "August",
               "September", "October", "November", "December"]
DAY_NAMES = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"]


def is_missing(v):
    if v is None:
        return True
    if isinstance(v, float):
        return v != v
    if isinstance(v, str):
        return v.strip() == ""
    return False


def num_missing(v):
    return v is None or (isinstance(v, float) and v != v)


def truth(v):
    """Vrai SAS : numérique non nul et non manquant. Une chaîne est convertie en nombre."""
    if isinstance(v, str):
        v = to_num(v)
    if v is None or v != v:
        return False
    return v != 0


def to_num(v, notes=None):
    """Conversion implicite caractère → numérique (informat BEST) ; invalide = manquant."""
    if isinstance(v, (int, float)):
        return float(v)
    if v is None:
        return MISSING
    s = str(v).strip()
    if s == "" or s == ".":
        return MISSING
    try:
        return float(s.replace(",", "")) if _looks_numeric(s) else _invalid(s, notes)
    except ValueError:
        return _invalid(s, notes)


def _looks_numeric(s):
    try:
        float(s)
        return True
    except ValueError:
        try:
            float(s.replace(",", ""))
            return "," in s and s.replace(",", "").replace(".", "", 1).lstrip("+-").isdigit()
        except ValueError:
            return False


def _invalid(s, notes):
    if notes is not None:
        notes.append(f"Donnée numérique invalide : « {s} »")
    return MISSING


def to_char(v, width=12):
    """Conversion implicite numérique → caractère : BESTw., alignée à droite (comme SAS)."""
    if isinstance(v, str):
        return v
    from .formats import best
    return best(v, width).rjust(width)


def compare(a, b):
    """-1, 0, 1 avec l'ordre SAS : manquant < tout nombre ; chaînes complétées par des blancs."""
    if isinstance(a, str) or isinstance(b, str):
        sa = a if isinstance(a, str) else to_char(a)
        sb = b if isinstance(b, str) else to_char(b)
        sa, sb = sa.rstrip(" "), sb.rstrip(" ")
        return (sa > sb) - (sa < sb)
    am, bm = num_missing(a), num_missing(b)
    if am and bm:
        return 0
    if am:
        return -1
    if bm:
        return 1
    return (a > b) - (a < b)


def sort_key_num(v):
    if v is None or v != v:
        return (0, 0.0)
    return (1, v)


def sort_key_char(v):
    return (v or "").rstrip(" ")


# --- dates ---------------------------------------------------------------------------------------

def date_from_sas(d):
    if num_missing(d):
        return None
    return EPOCH + _dt.timedelta(days=math.floor(d))


def sas_from_date(date):
    return float((date - EPOCH).days)


def datetime_from_sas(s):
    if num_missing(s):
        return None
    return EPOCH_DT + _dt.timedelta(seconds=s)


def sas_from_datetime(dt):
    delta = dt - EPOCH_DT
    return delta.days * 86400.0 + delta.seconds + delta.microseconds / 1e6


def mdy(m, d, y):
    try:
        return sas_from_date(_dt.date(int(y), int(m), int(d)))
    except (ValueError, TypeError, OverflowError):
        return MISSING


def year_cutoff(yy, cutoff=1940):
    yy = int(yy)
    if yy >= 100:
        return yy
    century = cutoff // 100 * 100
    y = century + yy
    if y < cutoff:
        y += 100
    return y
