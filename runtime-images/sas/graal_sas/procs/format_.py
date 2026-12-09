# SPDX-License-Identifier: Apache-2.0
"""PROC FORMAT : VALUE et INVALUE (plages, listes, LOW, HIGH, OTHER, bornes exclues -< <- , manquant).
CNTLIN= (formats construits depuis une table : FMTNAME, START, END, LABEL, TYPE, HLO, SEXCL, EEXCL, DEFAULT).
PICTURE, CNTLOUT= et MULTILABEL sont hors liste."""

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..lexer import Lexer
from .base import Proc


class ProcFormat(Proc):
    name = "FORMAT"
    interactive = True
    header_flags = {"FMTLIB", "NOREPLACE"}
    header_values = {"LIBRARY", "LIB", "CNTLOUT", "CNTLIN", "MAXLABLEN", "MAXSELEN"}
    header_datasets = set()
    statements = {"VALUE", "INVALUE", "PICTURE", "SELECT", "EXCLUDE", "RUN"}

    def __init__(self, session, lx, line):
        super().__init__(session, lx, line)
        if "CNTLOUT" in self.values:
            raise Unsupported("PROC FORMAT CNTLOUT=", line)
        self.cntlin = self.values.get("CNTLIN")

    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        k = lx.next().upper
        if k == "RUN":
            return
        if k == "PICTURE":
            raise Unsupported("PROC FORMAT PICTURE", line)
        if k in ("SELECT", "EXCLUDE"):
            return
        if k not in ("VALUE", "INVALUE"):
            raise Unsupported(f"L'instruction {k} de PROC FORMAT", line)
        self._value(lx, line, informat=(k == "INVALUE"))

    def _value(self, lx, line, informat):
        char = bool(lx.accept_op("$"))
        name = lx.expect_name("Nom de format")
        if name[-1].isdigit():
            raise SasError(f"Un nom de format ne se termine pas par un chiffre : {name}", line)
        fullname = ("$" if char else "") + name.upper()
        default_w = None
        if lx.accept_op("("):
            while not lx.accept_op(")"):
                o = lx.expect_name().upper()
                if o in ("MULTILABEL", "NOTSORTED"):
                    raise Unsupported(f"VALUE ({o})", line)
                if lx.accept_op("="):
                    v = lx.next()
                    if o == "DEFAULT":
                        default_w = int(v.value)
                    elif o in ("MIN", "MAX", "FUZZ"):
                        pass
                    else:
                        raise Unsupported(f"VALUE ({o}=)", line)
                elif o in ("UPCASE", "JUST"):
                    raise Unsupported(f"INVALUE ({o})", line)
        ranges = []
        other = None
        while not lx.at_end():
            items = [self._range(lx, line, char)]
            while lx.accept_op(","):
                items.append(self._range(lx, line, char))
            lx.expect_op("=")
            t = lx.next()
            if t.kind == "STR":
                label = t.value
            elif t.kind == "NUM":
                label = t.value if informat else (str(int(t.value)) if float(t.value).is_integer() else str(t.value))
            elif t.kind == "MISSING":
                label = V.MISSING if informat else "."
            elif t.kind == "NAME" and t.upper == "_SAME_":
                raise Unsupported("VALUE … = _SAME_", line)
            elif t.kind == "NAME" and t.upper == "_ERROR_":
                label = None
            elif t.is_op("["):
                f = lx.try_format()
                if not f:
                    raise SasError("Format imbriqué [format.] attendu", line)
                spec = F.check_format(f, line)
                lx.expect_op("]")
                label = ("FMT", spec.text())
            else:
                raise SasError("Libellé de format attendu (entre guillemets)", line)
            for it in items:
                if it == "OTHER":
                    other = label
                else:
                    lo, hi, lex, hex_ = it
                    ranges.append((lo, hi, lex, hex_, label))
        uf = F.UserFormat(fullname, ranges, other, default_w, is_informat=informat)
        F.CATALOG.add(uf)
        kind = "L'informat" if informat else "Le format"
        self.log.note(f"{kind} {fullname} a été écrit.")

    def _point(self, lx, line, char):
        t = lx.next()
        if t.is_op("-"):
            n = lx.next()
            if n.kind != "NUM":
                raise SasError("Nombre attendu", line)
            return -n.value
        if t.kind == "NUM":
            if char:
                return str(int(t.value)) if float(t.value).is_integer() else str(t.value)
            return t.value
        if t.kind == "STR":
            return t.value if char else V.to_num(t.value)
        if t.kind == "MISSING":
            return V.MISSING if not char else ""
        if t.kind == "NAME" and t.upper in ("LOW", "HIGH", "OTHER"):
            return t.upper
        raise SasError(f"Valeur de plage invalide « {lx._show(t)} »", line)

    def _range(self, lx, line, char):
        lo = self._point(lx, line, char)
        if lo == "OTHER":
            return "OTHER"
        lex = hex_ = False
        if lx.peek().is_op("<") and lx.peek(1).is_op("-"):
            lx.next()
            lx.next()
            lex = True
            if lx.accept_op("<"):
                hex_ = True
            hi = self._point(lx, line, char)
            return (lo, hi, lex, hex_)
        if lx.peek().is_op("-"):
            lx.next()
            if lx.accept_op("<"):
                hex_ = True
            hi = self._point(lx, line, char)
            return (lo, hi, lex, hex_)
        return (lo, lo, False, False)

    def execute(self):
        if self.cntlin:
            self._from_table(str(self.cntlin), self.line)

    def _from_table(self, name, line):
        """Une observation = une plage ; les observations d'un même FMTNAME (dans l'ordre de la table) font un
        format. TYPE N (défaut, ou C si FMTNAME commence par $), C, I (informat numérique), J (caractère)."""
        t = self.session.get_table(name, line)
        cols = {c.name.upper(): i for i, c in enumerate(t.columns)}
        for need in ("FMTNAME", "START", "LABEL"):
            if need not in cols:
                raise SasError(f"PROC FORMAT CNTLIN={name} : la colonne {need} manque", line)
        get = lambda r, k: (r[cols[k]] if k in cols else None)
        order, groups = [], {}
        for r in t.rows():
            fmt = str(get(r, "FMTNAME") or "").strip()
            if not fmt:
                raise SasError(f"PROC FORMAT CNTLIN={name} : FMTNAME vide", line)
            typ = str(get(r, "TYPE") or "").strip().upper()
            char = fmt.startswith("$") or typ in ("C", "J")
            informat = typ in ("I", "J") or fmt.startswith("@")
            key = (fmt.lstrip("$@").upper(), char, informat)
            if key not in groups:
                order.append(key)
                groups[key] = []
            groups[key].append(r)
        for key in order:
            base, char, informat = key
            if base[-1:].isdigit():
                raise SasError(f"Un nom de format ne se termine pas par un chiffre : {base}", line)
            ranges, other, default_w = [], None, None

            def point(v, hlo_flag):
                if hlo_flag:
                    return hlo_flag
                if char:
                    return "" if v is None else str(v).rstrip()
                if isinstance(v, str):
                    return V.MISSING if v.strip() in ("", ".") else V.to_num(v)
                return V.MISSING if v is None else float(v)

            for r in groups[key]:
                hlo = str(get(r, "HLO") or "").upper()
                label = get(r, "LABEL")
                if informat and not char:
                    label = V.to_num(label) if isinstance(label, str) else (V.MISSING if label is None else label)
                else:
                    label = "" if label is None else (label.rstrip() if isinstance(label, str) else F.best(label, 12).strip())
                if get(r, "DEFAULT") not in (None, "") and default_w is None:
                    d = get(r, "DEFAULT")
                    default_w = int(float(d)) if str(d).strip() not in ("", ".") else None
                if "O" in hlo:
                    other = label
                    continue
                if any(f in hlo for f in ("M", "F", "S", "R", "N", "I")):
                    raise Unsupported(f"PROC FORMAT CNTLIN : HLO='{hlo}'", line)
                start = get(r, "START")
                end = get(r, "END") if "END" in cols else start
                if end is None or (isinstance(end, str) and end.strip() == "" and not char):
                    end = start
                lo = point(start, "LOW" if "L" in hlo else None)
                hi = point(end, "HIGH" if "H" in hlo else None)
                lex = str(get(r, "SEXCL") or "N").upper().startswith("Y")
                hex_ = str(get(r, "EEXCL") or "N").upper().startswith("Y")
                ranges.append((lo, hi, lex, hex_, label))
            fullname = ("$" if char else "") + base
            F.CATALOG.add(F.UserFormat(fullname, ranges, other, default_w, is_informat=informat))
            kind = "L'informat" if informat else "Le format"
            self.log.note(f"{kind} {fullname} a été écrit ({len(ranges)} plage(s), table {name.upper()}).")
