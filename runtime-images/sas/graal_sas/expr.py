# SPDX-License-Identifier: Apache-2.0
"""Expressions SAS : un parseur à précédence (ordre des groupes I à VII de SAS) et un compilateur qui
rend des fermetures Python sur le PDV (une liste indexée). Aucun code n'est généré ni exécuté par
``eval`` : l'arbre est interprété."""

import math

from . import formats as F
from . import values as V
from .errors import SasError, Unsupported

CMP_OPS = {"=": "EQ", "EQ": "EQ", "^=": "NE", "~=": "NE", "¬=": "NE", "NE": "NE", "<": "LT", "LT": "LT",
           "<=": "LE", "LE": "LE", ">": "GT", "GT": "GT", ">=": "GE", "GE": "GE", "=:": "EQC"}


class Node:
    __slots__ = ("kind", "a", "b", "c", "line")

    def __init__(self, kind, a=None, b=None, c=None, line=None):
        self.kind, self.a, self.b, self.c, self.line = kind, a, b, c, line

    def __repr__(self):
        return f"Node({self.kind},{self.a!r},{self.b!r},{self.c!r})"


def literal_from_str(tok, line=None):
    if tok.suffix == "d":
        v = F._parse_date9(tok.value)
        if V.num_missing(v):
            raise SasError(f"Littéral de date invalide : '{tok.value}'d", line)
        return Node("num", v)
    if tok.suffix == "dt":
        v = F._parse_datetime(tok.value)
        if V.num_missing(v):
            raise SasError(f"Littéral de date-heure invalide : '{tok.value}'dt", line)
        return Node("num", v)
    if tok.suffix == "t":
        v = F._parse_time(tok.value)
        if V.num_missing(v):
            raise SasError(f"Littéral d'heure invalide : '{tok.value}'t", line)
        return Node("num", v)
    if tok.suffix == "x":
        try:
            return Node("str", bytes.fromhex(tok.value).decode("latin-1"))
        except ValueError:
            raise SasError(f"Littéral hexadécimal invalide : '{tok.value}'x", line)
    if tok.suffix == "n":
        return Node("var", tok.value)
    return Node("str", tok.value)


class ExprParser:
    def __init__(self, lx, is_array=lambda n: False, where=False):
        self.lx = lx
        self.is_array = is_array
        self.where = where

    def error(self, msg):
        raise SasError(msg, self.lx.line)

    def parse(self):
        return self.or_()

    def or_(self):
        left = self.and_()
        while True:
            t = self.lx.peek()
            if t.is_op("|", "!") or t.is_name("OR"):
                self.lx.next()
                left = Node("or", left, self.and_())
            else:
                return left

    def and_(self):
        left = self.cmp()
        while True:
            t = self.lx.peek()
            if t.is_op("&") or t.is_name("AND"):
                self.lx.next()
                left = Node("and", left, self.cmp())
            else:
                return left

    def _cmp_op(self):
        t = self.lx.peek()
        if t.kind == "OP" and t.value in CMP_OPS:
            if t.value == "<>" :
                return None
            return t.value
        if t.kind == "OP" and t.value == "<>" and self.where:
            return "^="
        if t.kind == "NAME" and t.upper in ("EQ", "NE", "LT", "LE", "GT", "GE"):
            return t.upper
        return None

    def cmp(self):
        left = self.concat()
        terms = []
        while True:
            t = self.lx.peek()
            op = self._cmp_op()
            if op:
                self.lx.next()
                if op == "=" and self.lx.peek().is_op(":"):
                    self.lx.next()
                    op = "=:"
                right = self.concat()
                terms.append(Node("cmp", CMP_OPS[op], left, right))
                left = right
                continue
            if t.is_name("IN") or (t.is_name("NOT") and self.lx.peek(1).is_name("IN")):
                neg = False
                if t.is_name("NOT"):
                    self.lx.next()
                    neg = True
                self.lx.next()
                vals = self.in_list()
                terms.append(Node("in", left, vals, neg))
                continue
            if self.where:
                node = self.where_ops(left)
                if node is not None:
                    terms.append(node)
                    continue
            break
        if not terms:
            return left
        node = terms[0]
        for tm in terms[1:]:
            node = Node("and", node, tm)
        return node

    def where_ops(self, left):
        lx = self.lx
        t = lx.peek()
        neg = False
        if t.is_name("NOT") and lx.peek(1).is_name("BETWEEN", "CONTAINS", "LIKE"):
            lx.next()
            neg = True
            t = lx.peek()
        if t.is_name("BETWEEN"):
            lx.next()
            lo = self.concat()
            if not lx.accept_name("AND"):
                self.error("BETWEEN … AND attendu")
            hi = self.concat()
            n = Node("and", Node("cmp", "GE", left, lo), Node("cmp", "LE", left, hi))
            return Node("not", n) if neg else n
        if t.is_name("CONTAINS") or t.is_op("?"):
            lx.next()
            n = Node("contains", left, self.concat())
            return Node("not", n) if neg else n
        if t.is_name("LIKE"):
            lx.next()
            n = Node("like", left, self.concat())
            return Node("not", n) if neg else n
        if t.is_name("IS"):
            lx.next()
            neg = bool(lx.accept_name("NOT"))
            if not lx.accept_name("MISSING", "NULL"):
                self.error("IS MISSING ou IS NULL attendu")
            n = Node("ismissing", left)
            return Node("not", n) if neg else n
        return None

    def in_list(self):
        lx = self.lx
        lx.expect_op("(")
        vals = []
        while True:
            t = lx.peek()
            if t.is_op(")"):
                lx.next()
                break
            if t.is_op(","):
                lx.next()
                continue
            neg = 1.0
            if t.is_op("-"):
                lx.next()
                neg = -1.0
                t = lx.peek()
            t = lx.next()
            if t.kind == "NUM":
                v = t.value * neg
                if lx.peek().is_op(":"):
                    lx.next()
                    hi = lx.next()
                    if hi.kind != "NUM":
                        self.error("Plage d'entiers invalide dans IN")
                    vals.extend(float(x) for x in range(int(v), int(hi.value) + 1))
                    continue
                vals.append(v)
            elif t.kind == "STR":
                vals.append(literal_from_str(t).a)
            elif t.kind == "MISSING":
                vals.append(V.MISSING)
            else:
                self.error("Constante attendue dans la liste IN")
        return vals

    def concat(self):
        left = self.add()
        while self.lx.peek().is_op("||", "!!"):
            self.lx.next()
            left = Node("concat", left, self.add())
        return left

    def add(self):
        left = self.mul()
        while self.lx.peek().is_op("+", "-"):
            op = self.lx.next().value
            left = Node("arith", op, left, self.mul())
        return left

    def mul(self):
        left = self.unary()
        while self.lx.peek().is_op("*", "/"):
            op = self.lx.next().value
            left = Node("arith", op, left, self.unary())
        return left

    def unary(self):
        t = self.lx.peek()
        if t.is_op("-", "+"):
            self.lx.next()
            x = self.unary()
            if t.value == "-":
                if x.kind == "num":
                    return Node("num", -x.a)
                return Node("neg", x)
            return x
        if t.is_op("^", "~", "¬") or t.is_name("NOT"):
            self.lx.next()
            return Node("not", self.unary())
        return self.power()

    def power(self):
        base = self.primary()
        while True:
            t = self.lx.peek()
            if t.is_op("**"):
                self.lx.next()
                base = Node("arith", "**", base, self.unary())
            elif t.is_op("<>") and not self.where:
                self.lx.next()
                base = Node("max", base, self.primary())
            elif t.is_op("><"):
                self.lx.next()
                base = Node("min", base, self.primary())
            else:
                return base

    def primary(self):
        lx = self.lx
        t = lx.next()
        if t.kind == "NUM":
            return Node("num", t.value)
        if t.kind == "STR":
            return literal_from_str(t, lx.line)
        if t.kind == "MISSING":
            return Node("num", V.MISSING)
        if t.is_op("("):
            e = self.or_()
            lx.expect_op(")")
            return e
        if t.kind == "NAME":
            name = t.value
            nxt = lx.peek()
            if t.upper in ("FIRST", "LAST") and nxt.is_op(".") and nxt.pos == t.end:
                lx.next()
                v = lx.expect_name("Nom de variable BY")
                return Node(t.upper.lower(), v)
            if nxt.is_op("{", "[") or (nxt.is_op("(") and self.is_array(name)):
                close = {"{": "}", "[": "]", "(": ")"}[nxt.value]
                lx.next()
                if lx.peek().is_op("*"):
                    lx.next()
                    lx.expect_op(close)
                    return Node("arrall", name)
                idx = [self.or_()]
                while lx.accept_op(","):
                    idx.append(self.or_())
                lx.expect_op(close)
                return Node("arr", name, idx)
            if nxt.is_op("("):
                lx.next()
                return self.call(name)
            return Node("var", name)
        self.error(f"Expression attendue, trouvé « {lx._show(t)} »")

    def call(self, name):
        lx = self.lx
        args = []
        if lx.accept_op(")"):
            return Node("call", name.upper(), args)
        while True:
            t = lx.peek()
            if t.is_op(","):
                # argument omis : f(a, , b)
                lx.next()
                args.append(Node("str", ""))
                continue
            if t.is_name("OF") and lx.peek(1).kind == "NAME" and not lx.peek(1).is_name("IN"):
                lx.next()
                items = []
                while True:
                    t2 = lx.peek()
                    if t2.is_op(")", ","):
                        break
                    if t2.kind == "NAME" and lx.peek(1).is_op("{", "[", "(") and lx.peek(2).is_op("*"):
                        nm = lx.next().value
                        close = {"{": "}", "[": "]", "(": ")"}[lx.next().value]
                        lx.next()
                        lx.expect_op(close)
                        items.append(("ARRAY", nm))
                        continue
                    from .table import read_varlist
                    toks = read_varlist(lx, stop_ops=(")", ","))
                    if not toks:
                        self.error("Liste OF invalide")
                    items.extend(("VARS", x) for x in toks)
                args.append(Node("of", items))
            else:
                fmt = None
                if len(args) == 1 and name.upper() in ("PUT", "INPUT"):
                    fmt = lx.try_format()
                args.append(Node("fmt", fmt) if fmt else self.or_())
            if lx.accept_op(","):
                continue
            lx.expect_op(")")
            break
        return Node("call", name.upper(), args)


# --- compilation -----------------------------------------------------------------------------------

def _num(v):
    if isinstance(v, float):
        return v
    if isinstance(v, str):
        return V.to_num(v)
    if v is None:
        return V.MISSING
    return float(v)


def _cmp_num(op):
    if op == "EQ":
        return lambda a, b: 1.0 if (a == b or (a != a and b != b)) else 0.0
    if op == "NE":
        return lambda a, b: 0.0 if (a == b or (a != a and b != b)) else 1.0
    if op == "LT":
        return lambda a, b: (1.0 if b == b else 0.0) if a != a else (0.0 if b != b else (1.0 if a < b else 0.0))
    if op == "LE":
        return lambda a, b: 1.0 if a != a else (0.0 if b != b else (1.0 if a <= b else 0.0))
    if op == "GT":
        return lambda a, b: (1.0 if a == a else 0.0) if b != b else (0.0 if a != a else (1.0 if a > b else 0.0))
    if op == "GE":
        return lambda a, b: 1.0 if b != b else (0.0 if a != a else (1.0 if a >= b else 0.0))
    raise SasError(f"opérateur {op}")


def _cmp_char(op):
    def norm(x):
        return x.rstrip(" ") if isinstance(x, str) else V.to_char(x).rstrip(" ")
    if op == "EQC":
        def eqc(a, b):
            a, b = norm(a), norm(b)
            n = min(len(a), len(b))
            return 1.0 if a[:n] == b[:n] else 0.0
        return eqc
    import operator
    f = {"EQ": operator.eq, "NE": operator.ne, "LT": operator.lt, "LE": operator.le, "GT": operator.gt,
         "GE": operator.ge}[op]
    return lambda a, b: 1.0 if f(norm(a), norm(b)) else 0.0


class Compiled:
    __slots__ = ("fn", "type", "length", "node")

    def __init__(self, fn, type_, length, node=None):
        self.fn, self.type, self.length, self.node = fn, type_, length, node

    @property
    def is_char(self):
        return self.type == "C"


class ExprCompiler:
    """``env`` fournit : var(name) -> objet Var (slot, type, length), array(name), is_array(name),
    of_list(items) -> [Var], note(msg), functions, session."""

    def __init__(self, env):
        self.env = env

    def compile(self, node):
        m = getattr(self, "c_" + node.kind)
        return m(node)

    def c_num(self, n):
        v = n.a
        return Compiled(lambda pdv: v, "N", 8, n)

    def c_str(self, n):
        v = n.a
        ln = max(len(n.a), 1)
        return Compiled(lambda pdv: v, "C", ln, n)

    def c_var(self, n):
        implicit = getattr(self.env, "implicit_ref", None)
        ref = implicit(n.a) if implicit is not None else None
        if ref is not None:
            return self.c_arr(ref)
        var = self.env.var(n.a)
        i = var.slot
        return Compiled(lambda pdv: pdv[i], var.type, var.length, n)

    def c_first(self, n):
        i = self.env.first_last("FIRST", n.a)
        return Compiled(lambda pdv: pdv[i], "N", 8, n)

    def c_last(self, n):
        i = self.env.first_last("LAST", n.a)
        return Compiled(lambda pdv: pdv[i], "N", 8, n)

    def c_arr(self, n):
        arr = self.env.array(n.a)
        if arr is None:
            raise SasError(f"Tableau {n.a} non défini", n.line)
        idx = [self.compile(x) for x in n.b]
        slots = arr.slots
        lows = arr.lows
        dims = arr.dims
        name = arr.name
        if len(idx) == 1:
            f = idx[0].fn
            lo = lows[0]
            size = len(slots)

            def get(pdv):
                k = f(pdv)
                if k != k:
                    raise SasError(f"Indice de tableau manquant ({name})")
                j = int(k) - lo
                if j < 0 or j >= size:
                    raise SasError(f"Indice de tableau hors limites : {name}[{int(k)}]")
                return pdv[slots[j]]
            return Compiled(get, arr.type, arr.length, n)
        fs = [c.fn for c in idx]

        def getm(pdv):
            j = 0
            for f, lo, d in zip(fs, lows, dims):
                k = int(f(pdv)) - lo
                if k < 0 or k >= d:
                    raise SasError(f"Indice de tableau hors limites : {name}")
                j = j * d + k
            return pdv[slots[j]]
        return Compiled(getm, arr.type, arr.length, n)

    def c_arrall(self, n):
        raise SasError(f"{n.a}[*] n'est permis que dans une liste OF ou dans DIM", n.line)

    def c_neg(self, n):
        x = self.compile(n.a)
        f = x.fn

        def neg(pdv):
            v = _num(f(pdv))
            return -v if v == v else v
        return Compiled(neg, "N", 8, n)

    def c_not(self, n):
        x = self.compile(n.a)
        f = x.fn
        return Compiled(lambda pdv: 0.0 if V.truth(f(pdv)) else 1.0, "N", 8, n)

    def c_and(self, n):
        a, b = self.compile(n.a).fn, self.compile(n.b).fn
        return Compiled(lambda pdv: 1.0 if (V.truth(a(pdv)) and V.truth(b(pdv))) else 0.0, "N", 8, n)

    def c_or(self, n):
        a, b = self.compile(n.a).fn, self.compile(n.b).fn
        return Compiled(lambda pdv: 1.0 if (V.truth(a(pdv)) or V.truth(b(pdv))) else 0.0, "N", 8, n)

    def c_arith(self, n):
        op = n.a
        a = self.compile(n.b)
        b = self.compile(n.c)
        fa, fb = a.fn, b.fn
        env = self.env
        conv_a = a.is_char
        conv_b = b.is_char
        if conv_a or conv_b:
            env.note_once("Des valeurs caractère ont été converties en valeurs numériques.")

        def get_a(pdv):
            v = fa(pdv)
            return V.to_num(v) if conv_a or not isinstance(v, float) else v

        def get_b(pdv):
            v = fb(pdv)
            return V.to_num(v) if conv_b or not isinstance(v, float) else v
        if op == "+":
            def f(pdv):
                return get_a(pdv) + get_b(pdv)
        elif op == "-":
            def f(pdv):
                return get_a(pdv) - get_b(pdv)
        elif op == "*":
            def f(pdv):
                x = get_a(pdv)
                y = get_b(pdv)
                return x * y
        elif op == "/":
            def f(pdv):
                x = get_a(pdv)
                y = get_b(pdv)
                if y == 0:
                    if x == x:
                        env.runtime_note("Division par zéro : le résultat est manquant.")
                    return V.MISSING
                return x / y
        else:
            def f(pdv):
                x = get_a(pdv)
                y = get_b(pdv)
                if x != x or y != y:
                    return V.MISSING
                try:
                    r = x ** y
                    if isinstance(r, complex):
                        return V.MISSING
                    return float(r)
                except (ZeroDivisionError, OverflowError):
                    return V.MISSING
        return Compiled(f, "N", 8, n)

    def c_max(self, n):
        a, b = self.compile(n.a).fn, self.compile(n.b).fn
        return Compiled(lambda pdv: (lambda x, y: x if V.compare(x, y) >= 0 else y)(_num(a(pdv)), _num(b(pdv))), "N", 8, n)

    def c_min(self, n):
        a, b = self.compile(n.a).fn, self.compile(n.b).fn
        return Compiled(lambda pdv: (lambda x, y: x if V.compare(x, y) <= 0 else y)(_num(a(pdv)), _num(b(pdv))), "N", 8, n)

    def padded(self, c):
        """La valeur d'une variable caractère telle que SAS la voit en concaténation : complétée."""
        if c.is_char and c.node is not None and c.node.kind in ("var", "arr"):
            f = c.fn
            ln = c.length
            return lambda pdv: f(pdv).ljust(ln)
        if not c.is_char:
            f = c.fn
            self.env.note_once("Des valeurs numériques ont été converties en valeurs caractère.")
            return lambda pdv: V.to_char(f(pdv), 12)
        return c.fn

    def c_concat(self, n):
        a = self.compile(n.a)
        b = self.compile(n.b)
        fa, fb = self.padded(a), self.padded(b)
        la = a.length if a.is_char else 12
        lb = b.length if b.is_char else 12
        return Compiled(lambda pdv: (fa(pdv) + fb(pdv)).rstrip(" "), "C", min(la + lb, 32767), n)

    def c_cmp(self, n):
        op = n.a
        a = self.compile(n.b)
        b = self.compile(n.c)
        fa, fb = a.fn, b.fn
        if op == "EQC" or (a.is_char and b.is_char):
            g = _cmp_char(op)
            return Compiled(lambda pdv: g(fa(pdv), fb(pdv)), "N", 8, n)
        if a.is_char or b.is_char:
            self.env.note_once("Des valeurs caractère ont été converties en valeurs numériques.")
        g = _cmp_num(op)
        return Compiled(lambda pdv: g(_num(fa(pdv)), _num(fb(pdv))), "N", 8, n)

    def c_in(self, n):
        x = self.compile(n.a)
        f = x.fn
        vals = n.b
        neg = n.c
        if x.is_char:
            s = {str(v).rstrip(" ") if isinstance(v, str) else V.to_char(v).strip() for v in vals}

            def fin(pdv):
                r = (f(pdv) or "").rstrip(" ") in s
                return 0.0 if r == neg else 1.0
        else:
            nums = [(_num(v)) for v in vals]
            has_missing = any(v != v for v in nums)
            s = {v for v in nums if v == v}

            def fin(pdv):
                v = _num(f(pdv))
                r = (v in s) if v == v else has_missing
                return 0.0 if r == neg else 1.0
        return Compiled(fin, "N", 8, n)

    def c_contains(self, n):
        a, b = self.compile(n.a).fn, self.compile(n.b).fn
        return Compiled(lambda pdv: 1.0 if str(b(pdv)).rstrip() in str(a(pdv)) else 0.0, "N", 8, n)

    def c_like(self, n):
        import re as _re
        a = self.compile(n.a).fn
        bnode = n.b
        if bnode.kind != "str":
            raise Unsupported("LIKE avec un motif non constant", n.line)
        pat = "".join(".*" if ch == "%" else "." if ch == "_" else _re.escape(ch) for ch in bnode.a)
        rx = _re.compile("^" + pat + "$", _re.S)
        return Compiled(lambda pdv: 1.0 if rx.match((a(pdv) or "").rstrip()) else 0.0, "N", 8, n)

    def c_ismissing(self, n):
        a = self.compile(n.a).fn
        return Compiled(lambda pdv: 1.0 if V.is_missing(a(pdv)) else 0.0, "N", 8, n)

    def c_of(self, n):
        raise SasError("OF n'est permis que comme argument de fonction", n.line)

    def c_call(self, n):
        from .functions import compile_call
        return compile_call(self, n)
