# SPDX-License-Identifier: Apache-2.0
"""The DATA step: statement parsing, compilation (building the PDV in order of appearance,
like SAS), then execution of the implicit loop over Python closures.

Semantics upheld (and verified by the corpus): non-retained variables reset to missing at the start
of each iteration; variables read by SET/MERGE retained until the next read; implicit OUTPUT at the end
of an iteration unless OUTPUT is explicit; FIRST./LAST.; MERGE BY = true SAS merge (one-to-many, values
retained within the group, IN=); concatenation and BY interleaving; end of the step at end of file
of a SET or an INPUT."""

import heapq
import math
import re

from . import formats as F
from . import values as V
from .dataset import RowEnv, apply_input_options, apply_output_options, parse_dsref
from .errors import SasError, StopStep, Unsupported
from .expr import Compiled, ExprCompiler, ExprParser, Node, literal_from_str
from .lexer import Lexer
from .table import Column, Table, expand_varlist, read_varlist

NORMAL, RETURN, DELETE, LEAVE, CONTINUE, STOP = 0, 1, 2, 3, 4, 5

UNSUPPORTED_STMTS = {"MODIFY": "MODIFY", "LINK": "LINK", "GOTO": "GOTO", "GO": "GO TO",
                     "DECLARE": "DECLARE (HASH objects)", "DCL": "DECLARE (HASH objects)", "WINDOW": "WINDOW",
                     "DISPLAY": "DISPLAY", "LOSTCARD": "LOSTCARD", "REMOVE": "REMOVE", "REPLACE": "REPLACE",
                     "DESCRIBE": "DESCRIBE", "EXECUTE": "EXECUTE", "REDIRECT": "REDIRECT", "LIST": "LIST",
                     "CARDS4": None, "DATALINES4": None}


class Var:
    __slots__ = ("name", "slot", "type", "length", "format", "informat", "label", "retained", "auto",
                 "init", "from_input", "temporary")

    def __init__(self, name, slot, type_=None, length=None):
        self.name = name
        self.slot = slot
        self.type = type_
        self.length = length
        self.format = None
        self.informat = None
        self.label = None
        self.retained = False
        self.auto = False
        self.init = None
        self.from_input = False
        self.temporary = False


class Array:
    def __init__(self, name, vars_, type_, length, dims, lows, temporary, index=None):
        self.name = name
        # implicit array (without dimension): its index variable (_I_ by default), read by DO OVER and
        # by any mention of the array without an index
        self.index = index
        self.vars = vars_
        self.slots = [v.slot for v in vars_]
        self.names = [v.name for v in vars_]
        self.type = type_
        self.length = length
        self.dims = dims
        self.lows = lows
        self.temporary = temporary


# --- analyse -----------------------------------------------------------------------------------

class S:
    """A parsed statement."""

    def __init__(self, kind, line, **kw):
        self.kind = kind
        self.line = line
        self.__dict__.update(kw)


class StepParser:
    def __init__(self, statements):
        self.stmts = statements  # [(text, line, datalines)]
        self.i = 0
        self.arrays = set()

    def is_array(self, name):
        return name.upper() in self.arrays

    def parse_block(self, until_end=False, owner="DO"):
        nodes = []
        while self.i < len(self.stmts):
            text, line, dl = self.stmts[self.i]
            lx = Lexer(text, line)
            if lx.at_end():
                self.i += 1
                continue
            t0 = lx.peek()
            if until_end and t0.is_name("END") and lx.peek(1).kind in ("EOF",):
                self.i += 1
                return nodes
            self.i += 1
            nodes.append(self.parse_stmt(lx, line, dl))
        if until_end:
            raise SasError(f"{owner} without END", self.stmts[-1][1] if self.stmts else None)
        return nodes

    def expr(self, lx):
        return ExprParser(lx, self.is_array).parse()

    def _peek_else(self):
        if self.i < len(self.stmts):
            text, line, dl = self.stmts[self.i]
            lx = Lexer(text, line)
            if lx.peek().is_name("ELSE"):
                self.i += 1
                lx.next()
                return self.parse_stmt(lx, line, dl)
        return None

    def parse_stmt(self, lx, line, dl):
        t = lx.peek()
        if t.kind != "NAME":
            raise SasError(f"Invalid statement: “{lx.text.strip()[:40]}”", line)
        kw = t.upper
        nxt = lx.peek(1)
        # assignment / sum statement
        if nxt.is_op("=") or (nxt.is_op("{", "[") or (nxt.is_op("(") and self.is_array(t.value))):
            if not (kw == "SUBSTR" and nxt.is_op("(") and not self.is_array(t.value)):
                return self.assignment(lx, line)
        if kw == "SUBSTR" and nxt.is_op("("):
            return self.assignment(lx, line)
        if nxt.is_op("+") and kw not in ("PUT", "INPUT", "FILE", "PUTLOG"):
            name = lx.next().value
            lx.next()
            e = self.expr(lx)
            self._end(lx)
            return S("SUM", line, var=name, expr=e)
        if nxt.is_op(":") and nxt.pos == t.end:
            raise Unsupported("Statement labeling (LINK/GOTO)", line)
        lx.next()
        m = getattr(self, "s_" + kw.lower(), None)
        if m is not None:
            return m(lx, line, dl)
        if kw in UNSUPPORTED_STMTS and UNSUPPORTED_STMTS[kw]:
            raise Unsupported(f"The DATA step {UNSUPPORTED_STMTS[kw]} statement", line)
        raise Unsupported(f"The DATA step {kw} statement", line)

    def _end(self, lx):
        if not lx.at_end():
            raise SasError(f"Expected end of statement, found '{lx._show(lx.peek())}'", lx.line)

    def assignment(self, lx, line):
        start = lx.raw_pos()
        target = ExprParser(lx, self.is_array).primary()
        if target.kind == "call" and target.a == "SUBSTR":
            pass
        elif target.kind not in ("var", "arr"):
            raise SasError("Invalid assignment target", line)
        lx.expect_op("=")
        e = self.expr(lx)
        self._end(lx)
        return S("ASSIGN", line, target=target, expr=e)

    # declarative and executable statements
    def s_set(self, lx, line, dl):
        return self._set_like(lx, line, "SET")

    def s_merge(self, lx, line, dl):
        return self._set_like(lx, line, "MERGE")

    def s_update(self, lx, line, dl):
        return self._set_like(lx, line, "UPDATE")

    def _set_like(self, lx, line, kind):
        refs = []
        opts = {}
        while not lx.at_end():
            t = lx.peek()
            if t.kind == "NAME" and lx.peek(1).is_op("=") and t.upper in ("END", "NOBS", "POINT", "KEY",
                                                                            "OPEN", "INDSNAME", "CUROBS", "UNIQUE",
                                                                            "UPDATEMODE"):
                k = lx.next().upper
                lx.next()
                if k == "UPDATEMODE" and kind == "UPDATE":
                    mode = lx.expect_name().upper()
                    if mode not in ("MISSINGCHECK", "NOMISSINGCHECK"):
                        raise SasError(f"UPDATEMODE={mode}: MISSINGCHECK or NOMISSINGCHECK expected", line)
                    opts[k] = mode
                    continue
                if k not in ("END", "NOBS", "POINT") or (kind == "UPDATE" and k != "END"):
                    raise Unsupported(f"{kind} … {k}=", line)
                opts[k] = lx.expect_name()
                continue
            refs.append(parse_dsref(lx))
        if not refs and kind == "SET":
            raise Unsupported("SET without a table (last table created)", line)
        return S(kind, line, refs=refs, opts=opts)

    def s_by(self, lx, line, dl):
        items = []
        notsorted = False
        desc = False
        while not lx.at_end():
            t = lx.next()
            if t.is_name("DESCENDING"):
                desc = True
                continue
            if t.is_name("NOTSORTED"):
                notsorted = True
                continue
            if t.is_name("GROUPFORMAT"):
                raise Unsupported("BY … GROUPFORMAT", line)
            if t.kind != "NAME":
                raise SasError("Variable name expected in BY", line)
            items.append((t.value, desc))
            desc = False
        return S("BY", line, items=items, notsorted=notsorted)

    def s_if(self, lx, line, dl):
        cond = self.expr(lx)
        if lx.at_end():
            return S("SUBSETIF", line, cond=cond)
        if not lx.accept_name("THEN"):
            raise SasError(f"THEN expected, found '{lx._show(lx.peek())}'", line)
        then = self.parse_stmt(lx, line, None) if not lx.at_end() else S("NULL", line)
        else_ = self._peek_else()
        return S("IF", line, cond=cond, then=then, else_=else_)

    def s_else(self, lx, line, dl):
        raise SasError("ELSE without IF … THEN", line)

    def s_where(self, lx, line, dl):
        also = bool(lx.accept_name("ALSO"))
        e = ExprParser(lx, where=True).parse()
        self._end(lx)
        return S("WHERE", line, expr=e, also=also)

    def s_do(self, lx, line, dl):
        if lx.at_end():
            body = self.parse_block(True)
            return S("DO", line, mode="block", body=body)
        t = lx.peek()
        if t.is_name("WHILE", "UNTIL") and lx.peek(1).is_op("("):
            mode = lx.next().upper.lower()
            lx.expect_op("(")
            c = self.expr(lx)
            lx.expect_op(")")
            self._end(lx)
            body = self.parse_block(True)
            return S("DO", line, mode=mode, cond=c, body=body)
        if t.is_name("OVER") and lx.peek(1).kind == "NAME":
            lx.next()
            arr = lx.expect_name("Array name")
            self._end(lx)
            body = self.parse_block(True)
            return S("DO", line, mode="over", array=arr, body=body)
        var = lx.expect_name("Index variable")
        lx.expect_op("=")
        specs = []
        while True:
            start = self.expr(lx)
            stop = by = None
            if lx.accept_name("TO"):
                stop = self.expr(lx)
                if lx.accept_name("BY"):
                    by = self.expr(lx)
            specs.append((start, stop, by))
            if not lx.accept_op(","):
                break
        wh = un = None
        if lx.accept_name("WHILE"):
            lx.expect_op("(")
            wh = self.expr(lx)
            lx.expect_op(")")
        elif lx.accept_name("UNTIL"):
            lx.expect_op("(")
            un = self.expr(lx)
            lx.expect_op(")")
        self._end(lx)
        body = self.parse_block(True)
        return S("DO", line, mode="iter", var=var, specs=specs, while_=wh, until=un, body=body)

    def s_end(self, lx, line, dl):
        raise SasError("END without DO or SELECT", line)

    def s_select(self, lx, line, dl):
        sel = None
        if lx.accept_op("("):
            sel = self.expr(lx)
            lx.expect_op(")")
        self._end(lx)
        whens = []
        other = None
        while True:
            if self.i >= len(self.stmts):
                raise SasError("SELECT without END", line)
            text, ln, dl2 = self.stmts[self.i]
            l2 = Lexer(text, ln)
            if l2.at_end():
                self.i += 1
                continue
            t = l2.next()
            self.i += 1
            if t.is_name("END") and l2.at_end():
                break
            if t.is_name("WHEN"):
                l2.expect_op("(")
                vals = [self.expr(l2)]
                while l2.accept_op(","):
                    vals.append(self.expr(l2))
                l2.expect_op(")")
                st = self.parse_stmt(l2, ln, None) if not l2.at_end() else S("NULL", ln)
                whens.append((vals, st))
                continue
            if t.is_name("OTHERWISE"):
                other = self.parse_stmt(l2, ln, None) if not l2.at_end() else S("NULL", ln)
                continue
            raise SasError("WHEN, OTHERWISE or END expected in SELECT", ln)
        return S("SELECT", line, sel=sel, whens=whens, other=other)

    def s_output(self, lx, line, dl):
        names = []
        while not lx.at_end():
            names.append(lx.dsname())
        return S("OUTPUT", line, names=names)

    def s_delete(self, lx, line, dl):
        self._end(lx)
        return S("DELETE", line)

    def s_return(self, lx, line, dl):
        return S("RETURN", line)

    def s_stop(self, lx, line, dl):
        return S("STOP", line)

    def s_leave(self, lx, line, dl):
        return S("LEAVE", line)

    def s_continue(self, lx, line, dl):
        return S("CONTINUE", line)

    def s_abort(self, lx, line, dl):
        return S("ABORT", line)

    def s_length(self, lx, line, dl):
        items = []
        pending = []
        default = None
        while not lx.at_end():
            t = lx.peek()
            if t.is_name("DEFAULT") and lx.peek(1).is_op("="):
                lx.next()
                lx.next()
                default = int(lx.next().value)
                continue
            if t.is_op("$"):
                lx.next()
                n = lx.next()
                if n.kind != "NUM":
                    raise SasError("Length expected after $", line)
                items.append((pending, "C", int(n.value)))
                pending = []
                continue
            if t.kind == "NUM":
                lx.next()
                items.append((pending, "N", int(t.value)))
                pending = []
                continue
            toks = read_varlist(lx, stop_ops=(";", "$"))
            if not toks:
                # "$10" stuck together: the lexer may have produced a $ then NUM
                raise SasError("Malformed LENGTH", line)
            # a number stuck behind (x 4) is read on the next turn
            pending.extend(toks)
        if pending:
            raise SasError("LENGTH: missing length for " + " ".join(pending), line)
        return S("LENGTH", line, items=items, default=default)

    def s_retain(self, lx, line, dl):
        groups = []
        cur = []
        while not lx.at_end():
            t = lx.peek()
            if t.kind in ("NUM", "STR", "MISSING") or t.is_op("-", "("):
                vals = []
                if t.is_op("("):
                    lx.next()
                    while not lx.accept_op(")"):
                        if lx.accept_op(","):
                            continue
                        vals.append(self._const(lx, line))
                else:
                    vals.append(self._const(lx, line))
                groups.append((cur, vals))
                cur = []
                continue
            toks = read_varlist(lx, stop_ops=(";", "(", "-")) if t.kind == "NAME" else None
            if not toks:
                raise SasError("Malformed RETAIN", line)
            cur.extend(toks)
        if cur:
            groups.append((cur, None))
        return S("RETAIN", line, groups=groups)

    def _const(self, lx, line):
        t = lx.next()
        sign = 1.0
        if t.is_op("-"):
            sign = -1.0
            t = lx.next()
        if t.kind == "NUM":
            return t.value * sign
        if t.kind == "STR":
            return literal_from_str(t, line).a
        if t.kind == "MISSING":
            return V.MISSING
        raise SasError("Constant expected", line)

    def s_format(self, lx, line, dl):
        return S("FORMAT", line, items=self._attr_list(lx, line, informat=False))

    def s_informat(self, lx, line, dl):
        return S("INFORMAT", line, items=self._attr_list(lx, line, informat=True))

    def _attr_list(self, lx, line, informat):
        items = []
        pending = []
        while not lx.at_end():
            fmt = lx.try_format()
            if fmt:
                spec = F.parse_spec(fmt)
                if informat:
                    if not F.known_informat(spec):
                        raise Unsupported(f"The informat {spec.text()}", line)
                else:
                    F.check_format(spec, line)
                items.append((pending, spec.text()))
                pending = []
                continue
            t = lx.peek()
            if t.is_name("DEFAULT") and lx.peek(1).is_op("="):
                raise Unsupported("FORMAT DEFAULT=", line)
            item = read_one_var(lx)
            if not item:
                raise SasError("Malformed format list", line)
            pending.append(item)
        if pending:
            items.append((pending, None))
        return items

    def s_label(self, lx, line, dl):
        items = []
        while not lx.at_end():
            name = lx.expect_name()
            lx.expect_op("=")
            t = lx.next()
            if t.kind != "STR":
                # label without quotes: up to the next "name ="
                raise SasError("LABEL: quoted label expected", line)
            items.append((name, t.value))
        return S("LABEL", line, items=items)

    def s_attrib(self, lx, line, dl):
        items = []
        while not lx.at_end():
            names = read_varlist(lx, stop_ops=(";",), stop_names=("LENGTH", "FORMAT", "INFORMAT", "LABEL"))
            attrs = {}
            while lx.peek().is_name("LENGTH", "FORMAT", "INFORMAT", "LABEL") and lx.peek(1).is_op("="):
                k = lx.next().upper
                lx.next()
                if k == "LENGTH":
                    if lx.accept_op("$"):
                        attrs["type"] = "C"
                    n = lx.next()
                    attrs["length"] = int(n.value)
                elif k in ("FORMAT", "INFORMAT"):
                    attrs[k.lower()] = F.parse_spec(lx.try_format() or lx.expect_name()).text()
                else:
                    attrs["label"] = lx.next().value
            items.append((names, attrs))
        return S("ATTRIB", line, items=items)

    def s_keep(self, lx, line, dl):
        return S("KEEP", line, vars=read_varlist(lx))

    def s_drop(self, lx, line, dl):
        return S("DROP", line, vars=read_varlist(lx))

    def s_rename(self, lx, line, dl):
        pairs = {}
        while not lx.at_end():
            old = lx.expect_name()
            lx.expect_op("=")
            new = lx.expect_name()
            pairs[old] = new
        return S("RENAME", line, pairs=pairs)

    def s_array(self, lx, line, dl):
        name = lx.expect_name("Array name")
        self.arrays.add(name.upper())
        open_ = lx.peek()
        implicit_index = None
        if not open_.is_op("{", "[", "("):
            open_ = None
            implicit_index = "_I_"
        elif open_.is_op("(") and lx.peek(1).kind == "NAME" and lx.peek(2).is_op(")"):
            # ARRAY name(index) elements: implicit array with a named index variable
            lx.next()
            implicit_index = lx.next().value
            lx.next()
            open_ = None
        if open_ is None:
            char = bool(lx.accept_op("$"))
            length = int(lx.next().value) if lx.peek().kind == "NUM" else None
            elems = read_varlist(lx, stop_ops=(";", "(")) if not lx.at_end() else []
            if not elems or not lx.at_end():
                raise SasError(f"Implicit array {name}: element list expected", line)
            return S("ARRAY", line, name=name, dims=[None], char=char, length=length, temporary=False,
                     elems=elems, init=None, index=implicit_index)
        lx.next()
        close = {"{": "}", "[": "]", "(": ")"}[open_.value]
        dims = []
        while True:
            if lx.accept_op("*"):
                dims.append(None)
            else:
                a = lx.next()
                if a.kind != "NUM":
                    raise SasError("Invalid array dimension", line)
                if lx.accept_op(":"):
                    b = lx.next()
                    dims.append((int(a.value), int(b.value)))
                else:
                    dims.append((1, int(a.value)))
            if not lx.accept_op(","):
                break
        lx.expect_op(close)
        char = bool(lx.accept_op("$"))
        length = None
        if lx.peek().kind == "NUM":
            length = int(lx.next().value)
        temporary = False
        elems = []
        init = None
        while not lx.at_end():
            t = lx.peek()
            if t.is_name("_TEMPORARY_"):
                lx.next()
                temporary = True
                continue
            if t.is_op("("):
                lx.next()
                init = []
                while not lx.accept_op(")"):
                    if lx.accept_op(","):
                        continue
                    t2 = lx.peek()
                    if t2.kind == "NUM" and lx.peek(1).is_op("*"):
                        k = int(lx.next().value)
                        lx.next()
                        if lx.accept_op("("):
                            vals = []
                            while not lx.accept_op(")"):
                                if lx.accept_op(","):
                                    continue
                                vals.append(self._const(lx, line))
                        else:
                            vals = [self._const(lx, line)]
                        init.extend(vals * k)
                        continue
                    init.append(self._const(lx, line))
                continue
            toks = read_varlist(lx, stop_ops=(";", "("))
            if not toks:
                raise SasError("Invalid array elements", line)
            elems.extend(toks)
        return S("ARRAY", line, name=name, dims=dims, char=char, length=length, temporary=temporary,
                 elems=elems, init=init, index=None)

    def s_call(self, lx, line, dl):
        name = lx.expect_name("CALL routine name").upper()
        lx.expect_op("(")
        node = ExprParser(lx, self.is_array).call(name)
        self._end(lx)
        return S("CALL", line, name=name, args=node.b)

    def s_infile(self, lx, line, dl):
        t = lx.next()
        if t.kind == "STR":
            src = ("path", t.value)
        elif t.kind == "NAME":
            if t.upper in ("DATALINES", "CARDS", "LINES", "DATALINES4", "CARDS4"):
                src = ("datalines", None)
            else:
                src = ("fileref", t.value)
        else:
            raise SasError("INFILE: file expected", line)
        opts = self._file_opts(lx, line, "INFILE")
        return S("INFILE", line, src=src, opts=opts)

    def _file_opts(self, lx, line, what):
        opts = {}
        while not lx.at_end():
            k = lx.expect_name(f"{what} option").upper()
            if lx.accept_op("="):
                t = lx.next()
                if t.kind == "STR":
                    v = t.value if t.suffix != "x" else literal_from_str(t).a
                elif t.kind == "NUM":
                    v = int(t.value)
                elif t.kind == "NAME":
                    v = t.value
                else:
                    raise SasError(f"{what} {k}=: invalid value", line)
                opts[k] = v
            else:
                opts[k] = True
        known = {"DLM", "DELIMITER", "DSD", "FIRSTOBS", "OBS", "MISSOVER", "TRUNCOVER", "FLOWOVER", "STOPOVER",
                 "END", "LRECL", "PAD", "TERMSTR", "ENCODING", "EXPANDTABS", "NOPAD", "RECFM", "MOD", "NOPRINT",
                 "NOTITLES", "DROPOVER", "TRUNCOVER", "LINESIZE", "LS", "PS", "PAGESIZE", "PRINT", "OLD",
                 "SCANOVER"}
        for k in opts:
            if k not in known:
                raise Unsupported(f"The {k} option of {what}", line)
        if "SCANOVER" in opts or "DROPOVER" in opts:
            raise Unsupported(f"{what} SCANOVER/DROPOVER", line)
        return opts

    def s_input(self, lx, line, dl):
        items = []
        hold = None
        while not lx.at_end():
            t = lx.peek()
            if t.is_op("@"):
                lx.next()
                n2 = lx.peek()
                if n2.is_op("@") and n2.pos == t.end:
                    lx.next()
                    hold = "@@"
                    continue
                if lx.at_end():
                    hold = "@"
                    continue
                if n2.kind == "NUM":
                    lx.next()
                    items.append(("abs", Node("num", n2.value)))
                    continue
                if n2.is_op("("):
                    lx.next()
                    e = self.expr(lx)
                    lx.expect_op(")")
                    items.append(("abs", e))
                    continue
                if n2.kind == "NAME":
                    lx.next()
                    items.append(("abs", Node("var", n2.value)))
                    continue
                raise Unsupported("INPUT @'text' (search pointer)", line)
            if t.is_op("+"):
                lx.next()
                n2 = lx.next()
                if n2.kind != "NUM":
                    raise SasError("INPUT +n: integer expected", line)
                items.append(("rel", int(n2.value)))
                continue
            if t.is_op("/"):
                lx.next()
                items.append(("newline",))
                continue
            if t.is_op("#"):
                raise Unsupported("INPUT #n (multiple lines per observation)", line)
            if t.is_op("("):
                lx.next()
                names = read_varlist(lx, stop_ops=(")",))
                lx.expect_op(")")
                lx.expect_op("(")
                fmts = []
                while not lx.accept_op(")"):
                    if lx.accept_op(","):
                        continue
                    f = lx.try_format()
                    if not f:
                        raise SasError("INPUT ( … ) ( informats ): informat expected", line)
                    fmts.append(f)
                items.append(("group", names, fmts))
                continue
            if t.kind == "NAME":
                name = lx.next().value
                if lx.peek().is_op("-") and lx.peek(1).kind == "NAME":
                    lx.next()
                    name = name + "-" + lx.next().value
                char = False
                rest = lx.rest()
                if rest.startswith("$") and re.match(r"^\$[A-Za-z]*\d*\.\d*", rest):
                    f = lx.try_format()
                    items.append(("fmt", name, f, None))
                    continue
                if lx.accept_op("$"):
                    char = True
                rest = lx.rest()
                m = re.match(r"^(\d+)\s*-\s*(\d+)", rest)
                m1 = re.match(r"^(\d+)(?![.\d])", rest)
                if m or m1:
                    if m:
                        a, b = int(m.group(1)), int(m.group(2))
                        lx.reset_to(lx.raw_pos() + m.end())
                    else:
                        a = b = int(m1.group(1))
                        lx.reset_to(lx.raw_pos() + m1.end())
                    d = None
                    m2 = re.match(r"^\s*\.(\d+)", lx.text[lx.pos:])
                    if m2 and not char:
                        d = int(m2.group(1))
                        lx.reset_to(lx.pos + m2.end())
                    items.append(("col", name, char, a, b, d))
                    continue
                if lx.peek().is_op(":", "&", "~"):
                    mod = lx.next().value
                    f = lx.try_format()
                    items.append(("mod", name, char, f, mod))
                    continue
                f = lx.try_format()
                if f:
                    items.append(("fmt", name, f, char))
                    continue
                items.append(("list", name, char))
                continue
            raise SasError(f"INPUT: unexpected element '{lx._show(t)}'", line)
        return S("INPUT", line, items=items, hold=hold)

    def s_datalines(self, lx, line, dl):
        return S("DATALINES", line, lines=dl.lines if dl else [])

    s_cards = s_datalines
    s_lines = s_datalines
    s_datalines4 = s_datalines
    s_cards4 = s_datalines

    def s_file(self, lx, line, dl):
        t = lx.next()
        if t.kind == "STR":
            dest = ("path", t.value)
        elif t.is_name("PRINT"):
            dest = ("print", None)
        elif t.is_name("LOG"):
            dest = ("log", None)
        elif t.kind == "NAME":
            dest = ("fileref", t.value)
        else:
            raise SasError("FILE: destination expected", line)
        opts = self._file_opts(lx, line, "FILE")
        return S("FILE", line, dest=dest, opts=opts)

    def s_put(self, lx, line, dl):
        return S("PUT", line, items=self._put_items(lx, line), log=False)

    def s_putlog(self, lx, line, dl):
        return S("PUT", line, items=self._put_items(lx, line), log=True)

    def s_error(self, lx, line, dl):
        return S("ERRORSTMT", line, items=self._put_items(lx, line))

    def _put_items(self, lx, line):
        items = []
        while not lx.at_end():
            t = lx.peek()
            if t.kind == "STR":
                lx.next()
                items.append(("lit", t.value))
                continue
            if t.is_op("@"):
                lx.next()
                if lx.at_end():
                    items.append(("hold",))
                    continue
                n2 = lx.next()
                if n2.is_op("@"):
                    items.append(("hold",))
                    continue
                if n2.kind == "NUM":
                    items.append(("abs", int(n2.value)))
                    continue
                raise Unsupported("PUT @ with an expression", line)
            if t.is_op("+"):
                lx.next()
                n2 = lx.next()
                items.append(("rel", int(n2.value)))
                continue
            if t.is_op("/"):
                lx.next()
                items.append(("newline",))
                continue
            if t.is_op("("):
                raise Unsupported("PUT ( list ) ( formats )", line)
            if t.kind == "NAME":
                if t.upper in ("_ALL_",):
                    lx.next()
                    items.append(("all",))
                    continue
                if t.upper == "_INFILE_":
                    lx.next()
                    items.append(("infile",))
                    continue
                if t.upper == "_PAGE_":
                    lx.next()
                    continue
                node = ExprParser(lx, self.is_array).primary()
                if node.kind not in ("var", "arr", "first", "last"):
                    raise SasError("PUT: variable name expected", line)
                named = False
                if lx.peek().is_op("=") :
                    lx.next()
                    named = True
                f = lx.try_format()
                items.append(("var", node, f, named))
                continue
            raise SasError(f"PUT: unexpected element '{lx._show(t)}'", line)
        return items

    def s_null(self, lx, line, dl):
        return S("NULL", line)


# --- compilation and execution --------------------------------------------------------------------

class InputSource:
    def __init__(self, lines, opts, name):
        first = int(opts.get("FIRSTOBS", 1))
        obs = opts.get("OBS")
        lines = list(lines)
        if obs is not None and obs is not True:
            lines = lines[: int(obs)]
        self.lines = lines[first - 1:]
        self.pos = 0
        self.name = name
        dlm = opts.get("DLM", opts.get("DELIMITER"))
        self.dsd = bool(opts.get("DSD"))
        self.dlm = dlm if dlm is not None else ("," if self.dsd else " ")
        if self.dlm is True:
            self.dlm = " "
        mode = "FLOWOVER"
        for k in ("MISSOVER", "TRUNCOVER", "STOPOVER", "FLOWOVER"):
            if opts.get(k):
                mode = k
        self.mode = mode
        self.expandtabs = bool(opts.get("EXPANDTABS"))
        self.end_var = opts.get("END")
        self.cur = None
        self.col = 0
        self.lineno = 0
        self.hold = None

    def next_line(self):
        if self.pos >= len(self.lines):
            return False
        s = self.lines[self.pos]
        if self.expandtabs:
            s = s.expandtabs(8)
        self.cur = s
        self.pos += 1
        self.lineno = self.pos
        self.col = 0
        return True

    def at_eof(self):
        return self.pos >= len(self.lines)

    def token(self, amp=False):
        """The next field in list input, or None at end of line."""
        s = self.cur or ""
        n = len(s)
        i = self.col
        d = self.dlm
        if self.dsd:
            if i > n:
                return None
            if i == n:
                # a delimiter at the end of a line announces a last empty field
                self.col = n + 1
                return "" if (n == 0 or s[n - 1] in d) else None
            if i < n and s[i] == '"':
                j = i + 1
                out = []
                while j < n:
                    if s[j] == '"':
                        if j + 1 < n and s[j + 1] == '"':
                            out.append('"')
                            j += 2
                            continue
                        j += 1
                        break
                    out.append(s[j])
                    j += 1
                # up to the delimiter
                while j < n and s[j] not in d:
                    out.append(s[j])
                    j += 1
                self.col = j + 1 if j < n else n + 1
                return "".join(out)
            j = i
            while j < n and s[j] not in d:
                j += 1
            tok = s[i:j]
            self.col = j + 1 if j < n else n + 1
            return tok
        # multiple delimiters = a single one; leading blanks are skipped
        while i < n and s[i] in d:
            i += 1
        if i >= n:
            self.col = n
            return None
        j = i
        if amp:
            while j < n and not (s[j] in d and (j + 1 >= n or s[j + 1] in d)):
                j += 1
        else:
            while j < n and s[j] not in d:
                j += 1
        self.col = j + 1 if j < n else n
        return s[i:j]

    def take(self, w):
        s = self.cur or ""
        out = s[self.col:self.col + w]
        self.col += w
        return out

    def remaining_blank(self):
        s = self.cur or ""
        if self.dsd:
            return self.col > len(s) or (self.col == len(s))
        rest = s[self.col:]
        return all(c in self.dlm for c in rest)


class DataStep:
    def __init__(self, session, data_stmt, statements):
        self.session = session
        self.log = session.log
        self.data_text, self.data_line = data_stmt
        self.statements = statements
        self.vars = {}
        self.order = []
        self.arrays = {}
        self.lags = []
        self.data_notes = []
        self.notes = {}
        self.outputs = []
        self.explicit_output = False
        self.reads = 0
        self.by = None
        self.where = None
        self.keep = None
        self.drop = []
        self.renames = {}
        self.infile = None
        self.datalines = None
        self.files = {}
        self.cur_file = ("log", None, {})
        self.input_vars = set()
        self.readers = []
        self.retain_all = False
        self.default_length = 8
        self.read_happened = False
        self.hold_output = False  # UPDATE: no implicit OUTPUT before the end of the BY group

    # --- expression compiler environment ---
    def declare(self, name, type_=None, length=None, define=True):
        key = name.upper()
        v = self.vars.get(key)
        if v is None:
            v = Var(name, len(self.order), type_, length)
            self.vars[key] = v
            self.order.append(v)
            if type_ == "N" and length is None:
                v.length = 8
            return v
        if type_ and v.type is None:
            v.type = type_
            if v.length is None:
                v.length = length if length else (8 if type_ == "N" else self.default_length)
        elif type_ and v.type != type_ and define:
            what = "character" if v.type == "C" else "numeric"
            raise SasError(f"Variable {v.name} was defined both as {what} and as "
                           f"{'character' if type_ == 'C' else 'numeric'}.")
        return v

    def implicit_ref(self, name):
        """Mention of an implicit array without an index: the element designated by its index variable."""
        arr = self.arrays.get(name.upper())
        if arr is not None and arr.index is not None:
            return Node("arr", arr.name, [Node("var", arr.index)])
        return None

    def var(self, name):
        if name.upper() in self.arrays:
            raise SasError(f"Array {name} is used without a subscript")
        v = self.declare(name)
        if v.type is None:
            v.type = "N"
            v.length = v.length or 8
        return v

    def first_last(self, kind, name):
        key = f"{kind}.{name.upper()}"
        if self.by is None or name.upper() not in {b.upper() for b, _ in self.by}:
            raise SasError(f"{kind}.{name}: {name} is not a BY variable of the step")
        v = self.vars.get(key)
        if v is None:
            v = self.declare(key, "N", 8)
            v.auto = True
            v.retained = True
        return v.slot

    def array(self, name):
        return self.arrays.get(name.upper())

    def is_array(self, name):
        return name.upper() in self.arrays

    def of_list(self, items):
        names = expand_varlist(items, [self._col(v) for v in self.order if not v.auto and not v.temporary])
        return [self.var(n) for n in names]

    def _col(self, v):
        return Column(v.name, v.type or "N", v.length or 8, v.format, v.informat, v.label)

    def note_once(self, msg):
        self.notes.setdefault(msg, 0)
        self.notes[msg] += 0

    def runtime_note(self, msg):
        self.notes[msg] = self.notes.get(msg, 0) + 1

    def register_lag(self, state, k, is_char):
        self.lags.append(state)

    # --- compilation ---
    def compile(self):
        lx = Lexer(self.data_text, self.data_line)
        lx.next()  # DATA
        refs = []
        while not lx.at_end():
            t = lx.peek()
            if t.is_op("/"):
                raise Unsupported("DATA … / VIEW= or step options", self.data_line)
            refs.append(parse_dsref(lx, allow_in=False))
        if not refs:
            refs = [None]
        for r in refs:
            if r is not None and r.name.upper() == "_NULL_":
                continue
            name = r.name if r is not None else self.session.next_data_name()
            self.outputs.append({"name": name, "opts": r.options if r else {}, "rows": []})
        self.n_slot = self.declare("_N_", "N", 8).slot
        self.vars["_N_"].auto = True
        self.vars["_N_"].retained = True
        self.err_slot = self.declare("_ERROR_", "N", 8).slot
        self.vars["_ERROR_"].auto = True
        self.vars["_ERROR_"].retained = True
        parser = StepParser(self.statements)
        nodes = parser.parse_block()
        self.parser = parser
        # preliminary pass: BY, WHERE, DATALINES, INFILE, explicit OUTPUT
        self._prescan(nodes)
        self.comp = ExprCompiler(self)
        self.body = self.compile_block(nodes)
        if self.infile is None and self.datalines is not None:
            self.infile = InputSource(self.datalines, {}, "DATALINES")
        for v in self.order:
            if v.type is None:
                v.type = "N"
                v.length = 8
            if v.length is None:
                v.length = 8 if v.type == "N" else self.default_length
        self._build_reset()

    def _prescan(self, nodes):
        stack = list(nodes)
        while stack:
            n = stack.pop(0)
            k = n.kind
            if k == "BY":
                self.by = n.items
                self.by_notsorted = n.notsorted
            elif k == "OUTPUT":
                self.explicit_output = True
            elif k == "DATALINES":
                self.datalines = n.lines
            elif k == "IF":
                stack.append(n.then)
                if n.else_:
                    stack.append(n.else_)
            elif k == "DO":
                stack.extend(n.body)
            elif k == "SELECT":
                stack.extend(st for _, st in n.whens)
                if n.other:
                    stack.append(n.other)
            elif k == "WHERE":
                self.where = n.expr if not n.also or self.where is None else Node("and", self.where, n.expr)

    def compile_block(self, nodes):
        fns = [f for f in (self.compile_stmt(n) for n in nodes) if f is not None]
        if not fns:
            return lambda pdv: NORMAL
        if len(fns) == 1:
            return fns[0]

        def block(pdv):
            for f in fns:
                c = f(pdv)
                if c:
                    return c
            return NORMAL
        return block

    def compile_stmt(self, n):
        m = getattr(self, "c_" + n.kind.lower())
        return m(n)

    def c_null(self, n):
        return None

    def c_by(self, n):
        return None

    def c_where(self, n):
        return None

    def c_datalines(self, n):
        return None

    def c_assign(self, n):
        tgt = n.target
        e = self.comp.compile(n.expr)
        if tgt.kind == "call":
            return self._substr_assign(tgt, e, n.line)
        if tgt.kind == "var" and self.implicit_ref(tgt.a) is not None:
            tgt = self.implicit_ref(tgt.a)
        if tgt.kind == "var":
            v = self.declare(tgt.a)
            if v.type is None:
                v.type = e.type
                if v.length is None:
                    v.length = e.length if e.type == "C" else 8
            slot = v.slot
            setter = self._setter(v.type, lambda: v.length, e)
            return lambda pdv: (pdv.__setitem__(slot, setter(pdv)), NORMAL)[1]
        arr = self.arrays.get(tgt.a.upper())
        if arr is None:
            raise SasError(f"Undefined array {tgt.a}", n.line)
        idx = [self.comp.compile(x).fn for x in tgt.b]
        setter = self._setter(arr.type, lambda: arr.length, e)
        slots, lows, dims = arr.slots, arr.lows, arr.dims
        name = arr.name

        def aset(pdv):
            j = 0
            for f, lo, d in zip(idx, lows, dims):
                k = f(pdv)
                if k != k:
                    raise SasError(f"Missing array subscript ({name})", n.line)
                kk = int(k) - lo
                if kk < 0 or kk >= d:
                    raise SasError(f"Array subscript out of bounds: {name}[{int(k)}]", n.line)
                j = j * d + kk
            pdv[slots[j]] = setter(pdv)
            return NORMAL
        return aset

    def _setter(self, vtype, get_len, e):
        f = e.fn
        if vtype == "C":
            if e.type == "N":
                self.note_once("Numeric values have been converted to character values.")

                def conv(pdv):
                    L = get_len()
                    return V.to_char(f(pdv), min(max(L, 1), 32)).strip(" ")[:L] if False else _num_to_char(f(pdv), L)
                return conv

            def sc(pdv):
                s = f(pdv)
                L = get_len()
                if len(s) > L:
                    s = s[:L]
                return s.rstrip(" ")
            return sc
        if e.type == "C":
            self.note_once("Character values have been converted to numeric values.")
            notes = self.data_notes

            def cn(pdv):
                return V.to_num(f(pdv), notes)
            return cn
        return f

    def _substr_assign(self, tgt, e, line):
        args = tgt.b
        if not args or args[0].kind != "var":
            raise SasError("SUBSTR on the left: a character variable is expected", line)
        v = self.var(args[0].a)
        if v.type != "C":
            raise SasError("SUBSTR on the left: the variable must be character", line)
        pos = self.comp.compile(args[1]).fn
        ln = self.comp.compile(args[2]).fn if len(args) > 2 else None
        f = e.fn
        slot = v.slot

        def sub(pdv):
            s = pdv[slot].ljust(v.length)
            p = int(pos(pdv)) - 1
            n = int(ln(pdv)) if ln else v.length - p
            val = f(pdv)
            val = val if isinstance(val, str) else V.to_char(val)
            val = val[:n].ljust(n)
            pdv[slot] = (s[:p] + val + s[p + n:])[: v.length].rstrip(" ")
            return NORMAL
        return sub

    def c_sum(self, n):
        v = self.declare(n.var, "N", 8)
        if v.type != "N":
            raise SasError(f"Sum statement: {v.name} is character", n.line)
        v.retained = True
        if v.init is None:
            v.init = 0.0
        e = self.comp.compile(n.expr)
        f = e.fn
        slot = v.slot
        conv = e.is_char

        def s(pdv):
            x = f(pdv)
            if conv:
                x = V.to_num(x)
            if x == x:
                cur = pdv[slot]
                pdv[slot] = x if cur != cur else cur + x
            return NORMAL
        return s

    def c_subsetif(self, n):
        c = self.comp.compile(n.cond).fn
        return lambda pdv: NORMAL if V.truth(c(pdv)) else DELETE

    def c_if(self, n):
        c = self.comp.compile(n.cond).fn
        t = self.compile_stmt(n.then) or (lambda pdv: NORMAL)
        e = (self.compile_stmt(n.else_) if n.else_ else None) or (lambda pdv: NORMAL)
        return lambda pdv: t(pdv) if V.truth(c(pdv)) else e(pdv)

    def c_do(self, n):
        if n.mode == "block":
            return self.compile_block(n.body)
        if n.mode == "over":
            arr = self.arrays.get(n.array.upper())
            if arr is None or arr.index is None:
                raise SasError(f"DO OVER {n.array}: {n.array} is not an implicit array", n.line)
            islot = self.vars[arr.index.upper()].slot
            size = len(arr.slots)
            body = self.compile_block(n.body)

            def over(pdv):
                for k in range(1, size + 1):
                    pdv[islot] = float(k)
                    r = body(pdv)
                    if r == LEAVE:
                        break
                    if r and r != CONTINUE:
                        return r
                else:
                    pdv[islot] = float(size + 1)  # like DO _I_ = 1 TO DIM: the index exits at DIM + 1
                return NORMAL
            return over
        if n.mode in ("while", "until"):
            c = self.comp.compile(n.cond).fn
            body = self.compile_block(n.body)
            if n.mode == "while":
                def dw(pdv):
                    while V.truth(c(pdv)):
                        r = body(pdv)
                        if r == LEAVE:
                            break
                        if r == CONTINUE:
                            continue
                        if r:
                            return r
                    return NORMAL
                return dw

            def du(pdv):
                while True:
                    r = body(pdv)
                    if r == LEAVE:
                        break
                    if r and r != CONTINUE:
                        return r
                    if V.truth(c(pdv)):
                        break
                return NORMAL
            return du
        # iterative
        specs_c = []
        for start, stop, by in n.specs:
            specs_c.append((self.comp.compile(start), self.comp.compile(stop) if stop else None,
                            self.comp.compile(by).fn if by else None))
        first = specs_c[0][0]
        if specs_c[0][1] is None and first.is_char:
            v = self.declare(n.var, "C", max(c[0].length for c in specs_c))
        else:
            v = self.declare(n.var, "N", 8)
        slot = v.slot
        wh = self.comp.compile(n.while_).fn if n.while_ is not None else None
        un = self.comp.compile(n.until).fn if n.until is not None else None
        body = self.compile_block(n.body)

        def run_body(pdv):
            if wh is not None and not V.truth(wh(pdv)):
                return "stop"
            r = body(pdv)
            if r == LEAVE:
                return "stop"
            if r and r != CONTINUE:
                return r
            if un is not None and V.truth(un(pdv)):
                return "stop"
            return None

        def it(pdv):
            for start, stop, by in specs_c:
                if stop is None:
                    pdv[slot] = start.fn(pdv)
                    r = run_body(pdv)
                    if r == "stop":
                        return NORMAL
                    if r:
                        return r
                    continue
                i = _numv(start.fn(pdv))
                hi = _numv(stop.fn(pdv))
                step = _numv(by(pdv)) if by else 1.0
                if i != i or hi != hi or step != step:
                    raise SasError("DO: missing bounds or increment", n.line)
                if step == 0:
                    raise SasError("DO: zero increment", n.line)
                pdv[slot] = i
                while (step > 0 and pdv[slot] <= hi + 1e-12) or (step < 0 and pdv[slot] >= hi - 1e-12):
                    r = run_body(pdv)
                    if r == "stop":
                        if wh is not None or un is not None:
                            pass
                        return NORMAL if r == "stop" and (wh is None or True) else r
                    if r:
                        return r
                    pdv[slot] = pdv[slot] + step
            return NORMAL

        # UNTIL: is the index incremented before the exit test in SAS? No: UNTIL is evaluated
        # after the body, before the increment; exiting leaves the index at its current value.
        return it

    def c_select(self, n):
        sel = self.comp.compile(n.sel) if n.sel is not None else None
        whens = []
        for vals, st in n.whens:
            cv = [self.comp.compile(v) for v in vals]
            whens.append((cv, self.compile_stmt(st) or (lambda pdv: NORMAL)))
        other = (self.compile_stmt(n.other) or (lambda pdv: NORMAL)) if n.other else None
        line = n.line

        def s(pdv):
            if sel is not None:
                x = sel.fn(pdv)
                for cv, st in whens:
                    for c in cv:
                        if V.compare(x, c.fn(pdv)) == 0:
                            return st(pdv)
            else:
                for cv, st in whens:
                    for c in cv:
                        if V.truth(c.fn(pdv)):
                            return st(pdv)
            if other is not None:
                return other(pdv)
            raise SasError("No WHEN clause was satisfied and there is no OTHERWISE", line)
        return s

    def c_output(self, n):
        if n.names:
            targets = []
            for nm in n.names:
                hit = [o for o in self.outputs if o["name"].upper() == nm.upper() or
                       o["name"].upper().split(".")[-1] == nm.upper().split(".")[-1] and "." not in nm]
                if not hit:
                    raise SasError(f"OUTPUT {nm}: the table is not in the DATA statement", n.line)
                targets.append(hit[0])
        else:
            targets = None

        def out(pdv):
            for o in (targets if targets is not None else self.outputs):
                o["rows"].append(tuple(pdv))
            return NORMAL
        return out

    def c_delete(self, n):
        return lambda pdv: DELETE

    def c_return(self, n):
        return lambda pdv: RETURN

    def c_stop(self, n):
        return lambda pdv: STOP

    def c_leave(self, n):
        return lambda pdv: LEAVE

    def c_continue(self, n):
        return lambda pdv: CONTINUE

    def c_abort(self, n):
        def ab(pdv):
            raise SasError("ABORT: the step and the program are stopped", n.line)
        return ab

    def c_length(self, n):
        if n.default:
            self.default_length = n.default
        for names, typ, ln in n.items:
            for nm in expand_varlist(names, [self._col(v) for v in self.order], n.line, allow_new=True):
                v = self.vars.get(nm.upper())
                if v is not None and v.type is not None:
                    if v.type != typ:
                        raise SasError(f"Variable {v.name} was defined both as character and as numeric.", n.line)
                    # a numeric variable lives on 8 bytes in the PDV: its storage length can be
                    # given again after SET without effect on values, and SAS says nothing
                    if typ == "C" and v.length != ln:
                        self.log.warning(f"The length of variable {v.name} has already been set; LENGTH is ignored.")
                    continue
                v = self.declare(nm, typ, ln)
                v.length = ln if typ == "C" else 8
        return None

    def c_retain(self, n):
        if not n.groups:
            self.retain_all = True
            return None
        for names, vals in n.groups:
            if not names:
                continue
            if len(names) == 1 and names[0].upper() == "_ALL_":
                self.retain_all = True
                continue
            resolved = expand_varlist(names, [self._col(v) for v in self.order], n.line, allow_new=True)
            for i, nm in enumerate(resolved):
                init = None
                if vals:
                    init = vals[i] if i < len(vals) else None
                    if init is None and len(vals) == 1:
                        init = vals[0]
                typ = None
                if init is not None:
                    typ = "C" if isinstance(init, str) else "N"
                v = self.declare(nm, typ, len(init) if isinstance(init, str) else None)
                v.retained = True
                if init is not None:
                    v.init = init
        return None

    def c_format(self, n):
        for names, spec in n.items:
            for nm in expand_varlist(names, [self._col(v) for v in self.order], n.line, allow_new=True):
                v = self.declare(nm, None, None, define=False)
                v.format = spec
        return None

    def c_informat(self, n):
        for names, spec in n.items:
            for nm in expand_varlist(names, [self._col(v) for v in self.order], n.line, allow_new=True):
                v = self.declare(nm, None, None, define=False)
                v.informat = spec
                if spec and v.type is None:
                    s = F.parse_spec(spec)
                    v.type = "C" if s.is_char else "N"
                    v.length = (s.w or 8) if s.is_char else 8
        return None

    def c_label(self, n):
        for name, text in n.items:
            v = self.declare(name, None, None, define=False)
            v.label = text
        return None

    def c_attrib(self, n):
        for names, attrs in n.items:
            for nm in expand_varlist(names, [self._col(v) for v in self.order], n.line, allow_new=True):
                typ = attrs.get("type") if "length" in attrs else None
                if "length" in attrs and typ is None:
                    typ = "N"
                v = self.declare(nm, typ, attrs.get("length"))
                if "length" in attrs and typ == "C":
                    v.length = attrs["length"]
                if "format" in attrs:
                    v.format = attrs["format"]
                if "informat" in attrs:
                    v.informat = attrs["informat"]
                if "label" in attrs:
                    v.label = attrs["label"]
        return None

    def c_keep(self, n):
        self.keep = (self.keep or []) + n.vars
        return None

    def c_drop(self, n):
        self.drop = self.drop + n.vars
        return None

    def c_rename(self, n):
        self.renames.update(n.pairs)
        return None

    def c_array(self, n):
        if len(n.dims) > 1 and any(d is None for d in n.dims):
            raise SasError("Multidimensional array with *", n.line)
        typ = "C" if n.char else None
        ln = n.length if n.char else None
        if n.char and ln is None:
            ln = 8
        if n.temporary:
            size = 1
            for d in n.dims:
                if d is None:
                    raise SasError("_TEMPORARY_ array with *", n.line)
                size *= d[1] - d[0] + 1
            vars_ = []
            for i in range(size):
                v = self.declare(f"__TMP_{n.name}_{i}", typ or "N", ln or 8)
                v.temporary = True
                v.retained = True
                v.auto = True
                vars_.append(v)
        else:
            if n.elems:
                names = expand_varlist(n.elems, [self._col(v) for v in self.order if not v.auto], n.line,
                                       allow_new=True)
            else:
                if n.dims[0] is None:
                    raise SasError(f"Array {n.name}[*] without elements", n.line)
                size = 1
                for d in n.dims:
                    size *= d[1] - d[0] + 1
                names = [f"{n.name}{i + 1}" for i in range(size)]
            vars_ = []
            for nm in names:
                v = self.declare(nm, typ, ln)
                if typ is None and v.type is None:
                    v.type = "N"
                    v.length = 8
                vars_.append(v)
            types = {v.type for v in vars_}
            if len(types) > 1:
                raise SasError(f"Array {n.name}: elements of different types", n.line)
            typ = vars_[0].type if vars_ else (typ or "N")
        if n.dims[0] is None:
            dims, lows = [len(vars_)], [1]
        else:
            dims = [d[1] - d[0] + 1 for d in n.dims]
            lows = [d[0] for d in n.dims]
            total = 1
            for d in dims:
                total *= d
            if total != len(vars_):
                raise SasError(f"Array {n.name}: {len(vars_)} elements for {total} slots", n.line)
        if n.init:
            for v, val in zip(vars_, n.init):
                v.init = val
                v.retained = True
        arr = Array(n.name, vars_, typ or (vars_[0].type if vars_ else "N"),
                    max((v.length or 8) for v in vars_) if vars_ else 8, dims, lows, n.temporary, n.index)
        if n.index is not None:
            iv = self.declare(n.index, "N", 8)
            if iv.type != "N":
                raise SasError(f"Implicit array {n.name}: index {n.index} must be numeric", n.line)
            iv.retained = True
            if n.index.upper() == "_I_":
                iv.auto = True  # _I_ is never written to the output table
            if iv.init is None:
                iv.init = 1.0
        self.arrays[n.name.upper()] = arr
        return None

    def c_call(self, n):
        name = n.name
        if name in ("SYMPUT", "SYMPUTX"):
            if len(n.args) < 2:
                raise SasError(f"CALL {name} takes two arguments", n.line)
            a = self.comp.compile(n.args[0]).fn
            b = self.comp.compile(n.args[1])
            fb = b.fn
            mp = self.session.macro
            x = name == "SYMPUTX"
            scope = None
            if x and len(n.args) > 2:
                scope = self.comp.compile(n.args[2]).fn

            def sym(pdv):
                nm = a(pdv)
                nm = nm if isinstance(nm, str) else V.to_char(nm)
                val = fb(pdv)
                if isinstance(val, str):
                    s = val.strip() if x else val
                else:
                    s = F.best(val, 32) if x else V.to_char(val, 12)
                if x and scope is not None and str(scope(pdv)).strip().upper().startswith("G"):
                    mp.globals.vars[nm.strip().upper()] = s
                else:
                    mp.symput(nm, s)
                return NORMAL
            return sym
        if name == "MISSING":
            targets = []
            for a in n.args:
                if a.kind == "of":
                    for kind, item in a.a:
                        if kind == "ARRAY":
                            targets.extend(self.arrays[item.upper()].vars)
                        else:
                            targets.extend(self.of_list([item]))
                elif a.kind == "var":
                    targets.append(self.var(a.a))
                else:
                    raise SasError("CALL MISSING: variables expected", n.line)

            def cm(pdv):
                for v in targets:
                    pdv[v.slot] = "" if v.type == "C" else V.MISSING
                return NORMAL
            return cm
        if name == "EXECUTE":
            a = self.comp.compile(n.args[0]).fn
            sess = self.session

            def ex(pdv):
                s = a(pdv)
                sess.call_execute(s if isinstance(s, str) else V.to_char(s))
                return NORMAL
            return ex
        if name == "STREAMINIT":
            from .functions import f_streaminit
            a = self.comp.compile(n.args[0]).fn
            return lambda pdv: (f_streaminit(a(pdv)), NORMAL)[1]
        if name in ("SLEEP",):
            return None
        raise Unsupported(f"CALL {name}", n.line)

    # SET / MERGE ---------------------------------------------------------------------------------
    def _load_ref(self, ref):
        t = self.session.get_table(ref.name, ref.line)
        return apply_input_options(t, ref.options, self.session, ref.line)

    def _declare_from(self, table, line):
        mapping = []
        for i, c in enumerate(table.columns):
            v = self.vars.get(c.key)
            if v is not None and v.type is not None and v.type != c.type:
                raise SasError(f"Variable {c.name} was defined both as character and as numeric.", line)
            if v is None or v.type is None:
                v = self.declare(c.name, c.type, c.length)
                if c.is_char:
                    v.length = v.length if v.length else c.length
            elif c.is_char and v.length is not None and c.length > v.length and v.from_input is False:
                self.log.warning(f"Multiple lengths were given for character variable {v.name}; "
                                 "values may be truncated.")
            if v.format is None and c.format:
                v.format = c.format
            if v.informat is None and c.informat:
                v.informat = c.informat
            if v.label is None and c.label:
                v.label = c.label
            v.retained = True
            v.from_input = True
            mapping.append((i, v))
        return mapping

    def _by_key_fn(self, table, line):
        idx = []
        for name, desc in self.by:
            i = table._index.get(name.upper())
            if i is None:
                raise SasError(f"BY variable {name} is not in the table read.", line)
            idx.append((i, table.columns[i].is_char, desc))

        def key(row):
            out = []
            for i, ch, desc in idx:
                v = row[i]
                k = V.sort_key_char(v) if ch else V.sort_key_num(v)
                out.append(_Desc(k) if desc else k)
            return tuple(out)
        return key

    def _check_sorted(self, rows, key, name, line):
        if self.by_notsorted:
            return
        prev = None
        for r in rows:
            k = key(r)
            if prev is not None and k < prev:
                raise SasError(f"BY variables are not sorted properly in table {name.upper()}.", line)
            prev = k

    def c_set(self, n):
        return self._compile_reader(n, merge=False)

    def c_merge(self, n):
        return self._compile_reader(n, merge=True)

    def c_update(self, n):
        """UPDATE master transaction; BY … — one observation per BY group, written at the END of the group:
        the master observation (if there is one), to which each transaction observation applies its
        non-missing values (UPDATEMODE=MISSINGCHECK, the default; NOMISSINGCHECK also applies the
        missing ones). The step runs once per transaction observation; the variables read stay
        in place within the group. A duplicate key in the master: WARNING, and the duplicates are written
        as is, like SAS."""
        line = n.line
        if len(n.refs) != 2:
            raise SasError("UPDATE expects exactly two tables: the master then the transaction", line)
        if not self.by:
            raise SasError("UPDATE requires a BY statement", line)
        if self.by_notsorted:
            raise Unsupported("UPDATE with BY NOTSORTED", line)
        nomiss = n.opts.get("UPDATEMODE") == "NOMISSINGCHECK"
        tables = [self._load_ref(r) for r in n.refs]
        mappings = [self._declare_from(t, line) for t in tables]
        in_slots = []
        for r in n.refs:
            if "IN" in r.options:
                v = self.declare(r.options["IN"], "N", 8)
                v.auto = True
                v.retained = True
                in_slots.append(v.slot)
            else:
                in_slots.append(None)
        end_slot = None
        if "END" in n.opts:
            v = self.declare(n.opts["END"], "N", 8)
            v.auto = True
            v.retained = True
            v.init = 0.0
            end_slot = v.slot
        rows = [list(t.rows()) for t in tables]
        if self.where is not None:
            for k, t in enumerate(tables):
                env = RowEnv(t, self.session, "WHERE")
                fn = ExprCompiler(env).compile(self.where).fn
                rows[k] = [r for r in rows[k] if V.truth(fn(r))]
        keys = [self._by_key_fn(t, line) for t in tables]
        for k, t in enumerate(tables):
            self._check_sorted(rows[k], keys[k], n.refs[k].name, line)
        by_names = {b.upper() for b, _ in self.by}
        types = {v.slot: v.type for mp in mappings for _, v in mp}
        nonby = sorted({v.slot for mp in mappings for _, v in mp if v.name.upper() not in by_names})
        groups = {}
        for k, rs in enumerate(rows):
            for r in rs:
                groups.setdefault(keys[k](r), ([], []))[k].append(r)
        events = []  # (start of group, master row, transaction row, IN master, IN transaction, write)
        gk_seq = []
        dup = False
        for gk in sorted(groups):
            master, trans = groups[gk]
            m0 = master[0] if master else None
            if not trans:
                events.append((True, m0, None, 1.0, 0.0, True))
                gk_seq.append(gk)
            for j, tr in enumerate(trans):
                events.append((j == 0, m0 if j == 0 else None, tr, 1.0 if master else 0.0, 1.0,
                               j == len(trans) - 1))
                gk_seq.append(gk)
            for extra in master[1:]:
                dup = True
                events.append((True, extra, None, 1.0, 0.0, True))
                gk_seq.append(gk)
        if dup:
            self.log.warning(f"The master table {n.refs[0].name.upper()} has several observations for a single "
                             "BY group: only the first one is updated.")
        flags = self._group_flags(gk_seq)
        by_slots_fl = [(self.first_last("FIRST", name), self.first_last("LAST", name)) for name, _ in self.by]
        self.readers.append(1)
        state = {"pos": 0}
        step = self
        nev = len(events)
        m_map, t_map = mappings

        def up(pdv):
            p = state["pos"]
            if p >= nev:
                raise StopStep()
            gstart, mrow, trow, in_m, in_t, write = events[p]
            state["pos"] = p + 1
            if gstart:
                for s in nonby:
                    pdv[s] = "" if types[s] == "C" else V.MISSING
            if mrow is not None:
                for (i, v) in m_map:
                    pdv[v.slot] = mrow[i]
            if trow is not None:
                for (i, v) in t_map:
                    val = trow[i]
                    if nomiss or not (val == "" or (isinstance(val, float) and val != val)):
                        pdv[v.slot] = val
            for s, val in zip(in_slots, (in_m, in_t)):
                if s is not None:
                    pdv[s] = val
            if end_slot is not None:
                pdv[end_slot] = 1.0 if p + 1 >= nev else 0.0
            for (fs, ls), (f, l) in zip(by_slots_fl, flags[p]):
                pdv[fs] = f
                pdv[ls] = l
            step.hold_output = not write
            step.read_happened = True
            return NORMAL
        return up

    def _compile_reader(self, n, merge):
        line = n.line
        tables = [self._load_ref(r) for r in n.refs]
        mappings = [self._declare_from(t, line) for t in tables]
        in_slots = []
        for r in n.refs:
            if "IN" in r.options:
                v = self.declare(r.options["IN"], "N", 8)
                v.auto = True
                v.retained = True
                in_slots.append(v.slot)
            else:
                in_slots.append(None)
        end_slot = None
        if "END" in n.opts:
            v = self.declare(n.opts["END"], "N", 8)
            v.auto = True
            v.retained = True
            v.init = 0.0
            end_slot = v.slot
        if "NOBS" in n.opts:
            v = self.declare(n.opts["NOBS"], "N", 8)
            v.auto = True
            v.retained = True
            v.init = float(sum(t.nobs for t in tables))
        rows = [t.rows() for t in tables]
        # truncation to the length of the PDV variable
        for k, (t, mp) in enumerate(zip(tables, mappings)):
            cut = [(i, v.length) for i, v in mp if v.type == "C" and t.columns[i].length > (v.length or 0)]
            if cut:
                fixed_rows = []
                for r in rows[k]:
                    r = list(r)
                    for i, L in cut:
                        if isinstance(r[i], str) and len(r[i]) > L:
                            r[i] = r[i][:L].rstrip(" ")
                    fixed_rows.append(tuple(r))
                rows[k] = fixed_rows
        if self.where is not None:
            for k, t in enumerate(tables):
                env = RowEnv(t, self.session, "WHERE")
                fn = ExprCompiler(env).compile(self.where).fn
                rows[k] = [r for r in rows[k] if V.truth(fn(r))]
        ds_slots = [[v.slot for _, v in mp] for mp in mappings]
        all_slots = sorted({s for sl in ds_slots for s in sl})
        types = {v.slot: v.type for mp in mappings for _, v in mp}
        by_slots_fl = []
        if self.by:
            for name, _ in self.by:
                f_ = self.first_last("FIRST", name)
                l_ = self.first_last("LAST", name)
                by_slots_fl.append((f_, l_))
        point_slot = None
        if "POINT" in n.opts:
            if merge or self.by:
                raise Unsupported("POINT= with MERGE or BY", line)
            v = self.declare(n.opts["POINT"], "N", 8)
            v.auto = True
            point_slot = v.slot
        self.readers.append(1)
        state = {"pos": 0, "last_ds": None}
        step = self

        if point_slot is not None:
            flat = [(k, r) for k, rs in enumerate(rows) for r in rs]

            def pt(pdv):
                p = pdv[point_slot]
                if p != p or int(p) < 1 or int(p) > len(flat):
                    raise SasError(f"POINT= out of bounds ({p})", line)
                k, r = flat[int(p) - 1]
                for (i, v) in mappings[k]:
                    pdv[v.slot] = r[i]
                step.read_happened = True
                return NORMAL
            return pt

        if not merge:
            if self.by:
                keys = [self._by_key_fn(t, line) for t in tables]
                for k, t in enumerate(tables):
                    self._check_sorted(rows[k], keys[k], n.refs[k].name, line)
                if self.by_notsorted:
                    events = [(k, r) for k, rs in enumerate(rows) for r in rs]
                else:
                    streams = [((keys[k](r), k, j), k, r) for k, rs in enumerate(rows) for j, r in enumerate(rs)]
                    events = [(k, r) for _, k, r in sorted(streams, key=lambda x: x[0])]
                flags = self._group_flags([keys[k](r) for k, r in events])
            else:
                events = [(k, r) for k, rs in enumerate(rows) for r in rs]
                flags = None
            nev = len(events)

            def rd(pdv):
                p = state["pos"]
                if p >= nev:
                    raise StopStep()
                k, r = events[p]
                state["pos"] = p + 1
                if state["last_ds"] is not None and state["last_ds"] != k:
                    mine = set(ds_slots[k])
                    for s in all_slots:
                        if s not in mine:
                            pdv[s] = "" if types[s] == "C" else V.MISSING
                state["last_ds"] = k
                for (i, v) in mappings[k]:
                    pdv[v.slot] = r[i]
                for kk, s in enumerate(in_slots):
                    if s is not None:
                        pdv[s] = 1.0 if kk == k else 0.0
                if end_slot is not None:
                    pdv[end_slot] = 1.0 if p + 1 >= nev else 0.0
                if flags:
                    fl = flags[p]
                    for (fs, ls), (f, l) in zip(by_slots_fl, fl):
                        pdv[fs] = f
                        pdv[ls] = l
                step.read_happened = True
                return NORMAL
            if nev == 0 and end_slot is not None:
                pass
            return rd

        # MERGE
        nonby = set(all_slots)
        if self.by:
            keys = [self._by_key_fn(t, line) for t in tables]
            by_names = {b.upper() for b, _ in self.by}
            nonby = {v.slot for mp in mappings for _, v in mp if v.name.upper() not in by_names}
            for k, t in enumerate(tables):
                self._check_sorted(rows[k], keys[k], n.refs[k].name, line)
            groups = {}
            for k, rs in enumerate(rows):
                for r in rs:
                    groups.setdefault(keys[k](r), [[] for _ in tables])[k].append(r)
            gkeys = sorted(groups) if not self.by_notsorted else list(groups)
            events = []
            gk_seq = []
            for gk in gkeys:
                per = groups[gk]
                m = max(len(x) for x in per)
                for it in range(m):
                    events.append((it == 0, [(x[it] if it < len(x) else None) for x in per],
                                   [1.0 if x else 0.0 for x in per]))
                    gk_seq.append(gk)
            flags = self._group_flags(gk_seq)
        else:
            m = max((len(x) for x in rows), default=0)
            events = []
            for it in range(m):
                events.append((False, [(x[it] if it < len(x) else "MISS") for x in rows],
                               [1.0 if it < len(x) else 0.0 for x in rows]))
            flags = None
        nev = len(events)

        def mg(pdv):
            p = state["pos"]
            if p >= nev:
                raise StopStep()
            gstart, per, ins = events[p]
            state["pos"] = p + 1
            if gstart:
                for s in nonby:
                    pdv[s] = "" if types[s] == "C" else V.MISSING
            for k, r in enumerate(per):
                if r is None:
                    continue
                if r == "MISS":
                    for (i, v) in mappings[k]:
                        pdv[v.slot] = "" if v.type == "C" else V.MISSING
                    continue
                for (i, v) in mappings[k]:
                    pdv[v.slot] = r[i]
            for kk, s in enumerate(in_slots):
                if s is not None:
                    pdv[s] = ins[kk]
            if end_slot is not None:
                pdv[end_slot] = 1.0 if p + 1 >= nev else 0.0
            if flags:
                for (fs, ls), (f, l) in zip(by_slots_fl, flags[p]):
                    pdv[fs] = f
                    pdv[ls] = l
            step.read_happened = True
            return NORMAL
        return mg

    def _group_flags(self, keys):
        n = len(keys)
        nb = len(self.by)
        out = []
        for i, k in enumerate(keys):
            fl = []
            for j in range(nb):
                first = 1.0 if i == 0 or keys[i - 1][: j + 1] != k[: j + 1] else 0.0
                last = 1.0 if i == n - 1 or keys[i + 1][: j + 1] != k[: j + 1] else 0.0
                fl.append((first, last))
            # FIRST.x implies FIRST of the following BY variables
            for j in range(1, nb):
                if fl[j - 1][0]:
                    fl[j] = (1.0, fl[j][1])
                if fl[j - 1][1]:
                    fl[j] = (fl[j][0], 1.0)
            out.append(fl)
        return out

    # INPUT ---------------------------------------------------------------------------------------
    def c_infile(self, n):
        kind, val = n.src
        if kind == "datalines":
            self._infile_opts = n.opts
            self.infile = ("DATALINES", n.opts)
            return None
        path = self.session.resolve_input(val if kind == "path" else None, val if kind == "fileref" else None, n.line)
        enc = n.opts.get("ENCODING", "utf-8")
        enc = {"WLATIN1": "latin-1", "LATIN1": "latin-1", "UTF8": "utf-8", "UTF-8": "utf-8"}.get(str(enc).upper(), enc)
        try:
            with open(path, encoding=enc, errors="replace", newline="") as f:
                text = f.read()
        except OSError as e:
            raise SasError(f"INFILE: cannot read “{val}” ({e.strerror})", n.line)
        lines = text.splitlines()
        self.infile = InputSource(lines, n.opts, path)
        return None

    def _source(self):
        if isinstance(self.infile, tuple):
            self.infile = InputSource(self.datalines or [], self.infile[1], "DATALINES")
        if self.infile is None:
            if self.datalines is None:
                raise SasError("INPUT without INFILE or DATALINES")
            self.infile = InputSource(self.datalines, {}, "DATALINES")
        return self.infile

    def _input_var(self, name, char, spec, line, length=None):
        v = self.vars.get(name.upper())
        if v is None or v.type is None:
            if spec is not None:
                s = F.parse_spec(spec)
                typ = "C" if s.is_char else "N"
                ln = (s.w or 8) if s.is_char else 8
            else:
                typ = "C" if char else "N"
                ln = length or 8
            if v is not None and v.informat and spec is None:
                s = F.parse_spec(v.informat)
                typ = "C" if s.is_char else "N"
                ln = (s.w or 8) if s.is_char else 8
            v = self.declare(name, typ, ln)
            if typ == "C" and v.length is None:
                v.length = ln
        elif char and v.type != "C":
            raise SasError(f"Variable {v.name} was defined both as numeric and as character.", line)
        self.input_vars.add(v.slot)
        return v

    def c_input(self, n):
        line = n.line
        ops = []
        infile_slot = None
        if "_INFILE_" not in self.vars:
            iv = self.declare("_INFILE_", "C", 32767)
            iv.auto = True
            iv.retained = True
        infile_slot = self.vars["_INFILE_"].slot
        items = []
        for it in n.items:
            if it[0] in ("list", "mod", "fmt", "col") and "-" in it[1]:
                for nm in expand_varlist([it[1]], [self._col(v) for v in self.order], line, allow_new=True):
                    items.append((it[0], nm) + tuple(it[2:]))
            else:
                items.append(it)
        for it in items:
            k = it[0]
            if k == "list":
                _, name, char = it
                v = self._input_var(name, char, None, line)
                ops.append(("list", v, None, False))
            elif k == "mod":
                _, name, char, f, mod = it
                v = self._input_var(name, char, f, line)
                spec = F.parse_spec(f) if f else (F.parse_spec(v.informat) if v.informat else None)
                if spec is not None and not F.known_informat(spec):
                    raise Unsupported(f"The informat {spec.text()}", line)
                ops.append(("list", v, spec, mod == "&"))
            elif k == "fmt":
                _, name, f, char = it
                spec = F.parse_spec(f)
                if not F.known_informat(spec):
                    raise Unsupported(f"The informat {spec.text()}", line)
                v = self._input_var(name, spec.is_char, f, line)
                ops.append(("fmt", v, spec))
            elif k == "col":
                _, name, char, a, b, d = it
                v = self._input_var(name, char, None, line, length=b - a + 1)
                ops.append(("col", v, a, b, d))
            elif k == "group":
                _, names, fmts = it
                specs = []
                for f in fmts:
                    m = re.match(r"^(\d+)\*(.*)$", f)
                    specs.append(F.parse_spec(f))
                resolved = expand_varlist(names, [self._col(v) for v in self.order], line, allow_new=True)
                for i, nm in enumerate(resolved):
                    spec = specs[i % len(specs)]
                    v = self._input_var(nm, spec.is_char, spec.text(), line)
                    ops.append(("fmt", v, spec))
            elif k == "abs":
                ops.append(("abs", self.comp.compile(it[1]).fn))
            elif k == "rel":
                ops.append(("rel", it[1]))
            elif k == "newline":
                ops.append(("newline",))
        hold = n.hold
        step = self
        notes = self.data_notes
        end_slot = [None]

        def get_src():
            src = step._source()
            if src.end_var and end_slot[0] is None:
                ev = step.vars.get(src.end_var.upper())
                end_slot[0] = ev.slot if ev else None
            return src

        if isinstance(self.infile, InputSource) and self.infile.end_var or (isinstance(self.infile, tuple) and self.infile[1].get("END")):
            name = self.infile.end_var if isinstance(self.infile, InputSource) else self.infile[1]["END"]
            v = self.declare(name, "N", 8)
            v.auto = True
            v.retained = True
            v.init = 0.0

        def store(pdv, v, raw, spec, src):
            if v.type == "C":
                s = raw if spec is None else F.informat_value(raw, spec, notes)
                if spec is None:
                    s = s.strip() if not (isinstance(raw, str) and raw.startswith(" ") and False) else s
                if s == "." and spec is None:
                    s = ""
                pdv[v.slot] = s[: v.length].rstrip(" ")
            else:
                if spec is None:
                    t = raw.strip()
                    if t in ("", "."):
                        val = V.MISSING
                    else:
                        try:
                            val = float(t)
                        except ValueError:
                            val = F.informat_value(t, F.parse_spec("BEST32."), None)
                            if V.num_missing(val):
                                notes.append(f"Invalid data for {v.name} at line {src.lineno}: '{t}'")
                                pdv[step.err_slot] = 1.0
                else:
                    before = len(notes)
                    val = F.informat_value(raw, spec, notes)
                    if len(notes) > before:
                        notes[-1] = f"{notes[-1]} (variable {v.name}, line {src.lineno})"
                        pdv[step.err_slot] = 1.0
                pdv[v.slot] = val

        def inp(pdv):
            src = get_src()
            if src.hold is None or src.cur is None:
                if not src.next_line():
                    raise StopStep()
            elif src.hold == "@@" and src.remaining_blank() and any(op[0] in ("list",) for op in ops[:1]):
                if not src.next_line():
                    raise StopStep()
            src.hold = None
            step.read_happened = True
            pdv[infile_slot] = src.cur or ""
            for op in ops:
                k = op[0]
                if k == "list":
                    v, spec, amp = op[1], op[2], op[3]
                    tok = src.token(amp)
                    if tok is None:
                        if src.mode == "FLOWOVER":
                            while tok is None:
                                if not src.next_line():
                                    step.log.note("End of data reached in the middle of an INPUT (LOST CARD).")
                                    raise StopStep()
                                step.runtime_note("SAS went to a new line: INPUT read past the end of a line.")
                                pdv[infile_slot] = src.cur
                                tok = src.token(amp)
                        elif src.mode == "STOPOVER":
                            raise SasError(f"INPUT: insufficient data at line {src.lineno} (STOPOVER)")
                        else:
                            pdv[v.slot] = "" if v.type == "C" else V.MISSING
                            continue
                    store(pdv, v, tok, spec, src)
                elif k == "fmt":
                    v, spec = op[1], op[2]
                    w = spec.w or (F.format_width(spec) if not spec.is_char else (v.length or 8))
                    s = src.cur or ""
                    if src.col >= len(s) and src.mode in ("MISSOVER", "TRUNCOVER"):
                        pdv[v.slot] = "" if v.type == "C" else V.MISSING
                        src.col += w
                        continue
                    raw = src.take(w)
                    if src.mode == "MISSOVER" and len(raw) < w and raw.strip():
                        pdv[v.slot] = "" if v.type == "C" else V.MISSING
                        continue
                    store(pdv, v, raw, spec, src)
                elif k == "col":
                    v, a, b, d = op[1], op[2], op[3], op[4]
                    s = src.cur or ""
                    raw = s[a - 1:b]
                    src.col = b
                    if v.type == "C":
                        pdv[v.slot] = raw.strip()[: v.length]
                    else:
                        t = raw.strip()
                        if t in ("", "."):
                            pdv[v.slot] = V.MISSING
                        else:
                            spec = F.FormatSpec("", None, d) if d else None
                            if spec:
                                pdv[v.slot] = F.informat_value(t, spec, notes)
                            else:
                                try:
                                    pdv[v.slot] = float(t)
                                except ValueError:
                                    notes.append(f"Invalid data for {v.name} at line {src.lineno}: '{t}'")
                                    pdv[step.err_slot] = 1.0
                                    pdv[v.slot] = V.MISSING
                elif k == "abs":
                    p = op[1](pdv)
                    src.col = max(int(p) - 1, 0)
                elif k == "rel":
                    src.col = max(src.col + op[1], 0)
                elif k == "newline":
                    if not src.next_line():
                        raise StopStep()
                    pdv[infile_slot] = src.cur
            if end_slot[0] is not None:
                pdv[end_slot[0]] = 1.0 if src.at_eof() else 0.0
            if hold:
                src.hold = hold
            return NORMAL
        self.readers.append(1)
        return inp

    # FILE / PUT ----------------------------------------------------------------------------------
    def c_file(self, n):
        kind, val = n.dest
        step = self

        def f(pdv):
            step.cur_file = (kind, val, n.opts)
            return NORMAL
        if not hasattr(self, "_first_file"):
            self._first_file = True
            self.cur_file = (kind, val, n.opts)
        return f

    def c_put(self, n):
        return self._compile_put(n.items, force_log=n.log, error=False)

    def c_errorstmt(self, n):
        return self._compile_put(n.items, force_log=True, error=True)

    def _compile_put(self, items, force_log, error):
        ops = []
        for it in items:
            k = it[0]
            if k == "var":
                node, f, named = it[1], it[2], it[3]
                c = self.comp.compile(node)
                spec = F.parse_spec(f) if f else None
                if spec is not None:
                    F.check_format(spec)
                name = node.a if node.kind == "var" else (f"{node.kind.upper()}.{node.a}" if node.kind in ("first", "last") else node.a)
                var = self.vars.get(name.upper()) if node.kind == "var" else None
                ops.append(("var", c.fn, spec, named, name, var))
            else:
                ops.append(it)
        step = self
        state = {"buf": None}

        def put(pdv):
            dest = ("log", None, {}) if force_log else step.cur_file
            dsd = bool(dest[2].get("DSD")) if dest[2] else False
            dlm = dest[2].get("DLM", dest[2].get("DELIMITER", "," if dsd else " ")) if dest[2] else " "
            buf = state["buf"] if state["buf"] is not None else []
            col = sum(len(x) for x in buf)
            lines = []
            fields = []
            hold = False

            def flush_line():
                nonlocal buf
                if dsd:
                    lines.append(dlm.join(fields))
                    fields.clear()
                else:
                    lines.append("".join(buf).rstrip(" "))
                buf = []

            for op in ops:
                k = op[0]
                if k == "lit":
                    if dsd:
                        fields.append(op[1])
                    else:
                        buf.append(op[1])
                elif k == "var":
                    fn, spec, named, name, var = op[1], op[2], op[3], op[4], op[5]
                    v = fn(pdv)
                    fmt = spec.text() if spec else (var.format if var is not None and var.format else None)
                    if spec is not None:
                        s = F.format_value(v, spec)
                    else:
                        s = F.default_display(v, fmt)
                        if isinstance(v, str):
                            s = v
                    if dsd:
                        s2 = s.strip()
                        if any(ch in s2 for ch in (dlm + '"')):
                            s2 = '"' + s2.replace('"', '""') + '"'
                        fields.append(s2)
                    else:
                        if named:
                            buf.append(f"{name}={s.strip() if spec is None else s} ")
                        else:
                            buf.append((s if spec is not None else s.strip()) + ("" if spec is not None else " "))
                elif k == "all":
                    parts = []
                    for var in step.order:
                        if var.temporary or var.name.startswith("__"):
                            continue
                        val = pdv[var.slot]
                        parts.append(f"{var.name}={F.default_display(val, var.format)}")
                    buf.append(" ".join(parts) + " ")
                elif k == "infile":
                    src = step.infile if isinstance(step.infile, InputSource) else None
                    buf.append((src.cur if src and src.cur else "") + " ")
                elif k == "abs":
                    cur = "".join(buf)
                    target = op[1] - 1
                    if len(cur) < target:
                        cur = cur.ljust(target)
                    else:
                        cur = cur[:target]
                    buf = [cur]
                elif k == "rel":
                    buf.append(" " * op[1] if op[1] > 0 else "")
                elif k == "newline":
                    flush_line()
                elif k == "hold":
                    hold = True
            if hold:
                state["buf"] = buf
            else:
                flush_line()
                state["buf"] = None
            for ln in lines:
                step.session.put_line(dest, ln, step)
            if error:
                pdv[step.err_slot] = 1.0
            return NORMAL
        return put

    # --- execution ---------------------------------------------------------------------------
    def _build_reset(self):
        self.reset_slots = []
        for v in self.order:
            retained = v.retained or v.auto or v.temporary or self.retain_all
            if not retained:
                self.reset_slots.append((v.slot, "" if v.type == "C" else V.MISSING))

    def initial_pdv(self):
        pdv = []
        for v in self.order:
            if v.init is not None:
                val = v.init
                if v.type == "C" and not isinstance(val, str):
                    val = _num_to_char(val, v.length)
                if v.type == "N" and isinstance(val, str):
                    val = V.to_num(val)
                pdv.append(val)
            else:
                pdv.append("" if v.type == "C" else V.MISSING)
        return pdv

    def run(self):
        pdv = self.initial_pdv()
        body = self.body
        has_reads = bool(self.readers)
        implicit = not self.explicit_output
        reset = self.reset_slots
        n = 0
        n_slot, err_slot = self.n_slot, self.err_slot
        outputs = self.outputs
        while True:
            n += 1
            pdv[n_slot] = float(n)
            pdv[err_slot] = 0.0
            if n > 1:
                for s, mv in reset:
                    pdv[s] = mv
            self.read_happened = False
            try:
                code = body(pdv)
            except StopStep:
                break
            if code == STOP:
                break
            if code in (NORMAL, RETURN, LEAVE, CONTINUE) and implicit and not self.hold_output:
                row = tuple(pdv)
                for o in outputs:
                    o["rows"].append(row)
            if not has_reads:
                break
            if not self.read_happened:
                self.log.note("The DATA step stopped: an iteration read no data (looping).")
                break
        self.iterations = n
        return self.finish()

    def output_columns(self):
        auto = {v.slot for v in self.order if v.auto or v.temporary or v.name.upper() == "_INFILE_"}
        cols = [v for v in self.order if v.slot not in auto]
        allc = [self._col(v) for v in cols]
        names = [c.name for c in allc]
        if self.keep is not None:
            ks = {k.upper() for k in expand_varlist(self.keep, allc, None)}
            names = [nm for nm in names if nm.upper() in ks]
        if self.drop:
            ds = {k.upper() for k in expand_varlist(self.drop, allc, None)}
            names = [nm for nm in names if nm.upper() not in ds]
        keep = {nm.upper() for nm in names}
        return [v for v in cols if v.name.upper() in keep]

    def finish(self):
        cols = self.output_columns()
        rmap = {k.upper(): v for k, v in self.renames.items()}
        created = []
        for o in self.outputs:
            slots = [v.slot for v in cols]
            rows = [tuple(r[s] for s in slots) for r in o["rows"]]
            columns = []
            for v in cols:
                columns.append(Column(rmap.get(v.name.upper(), v.name), v.type, v.length or 8, v.format, v.informat,
                                      v.label))
            t = Table.from_rows(columns, rows)
            t = apply_output_options(t, o["opts"], self.session)
            created.append((o["name"], t))
        return created

    def report_notes(self):
        for msg, cnt in self.notes.items():
            if cnt:
                self.log.note(f"{msg} ({cnt} times)")
            else:
                self.log.note(msg)
        for m in self.data_notes[:20]:
            self.log.note(m)
        if len(self.data_notes) > 20:
            self.log.note(f"… {len(self.data_notes) - 20} more invalid data.")


def read_one_var(lx):
    """A single variable list element: ``x``, ``x1-x3``, ``a--b`` or ``pre:``."""
    t = lx.peek()
    if t.kind != "NAME":
        return None
    lx.next()
    name = t.value
    nxt = lx.peek()
    if nxt.is_op("-"):
        lx.next()
        if lx.peek().is_op("-"):
            lx.next()
            return name + "--" + lx.expect_name()
        return name + "-" + lx.expect_name()
    if nxt.is_op(":") and nxt.pos == t.end:
        lx.next()
        return name + ":"
    return name


class _Desc:
    """Inverted sort key (BY DESCENDING)."""

    __slots__ = ("k",)

    def __init__(self, k):
        self.k = k

    def __lt__(self, o):
        return self.k > o.k

    def __gt__(self, o):
        return self.k < o.k

    def __eq__(self, o):
        return self.k == o.k

    def __le__(self, o):
        return self.k >= o.k

    def __ge__(self, o):
        return self.k <= o.k

    def __hash__(self):
        return hash(self.k)


def _numv(x):
    if isinstance(x, float):
        return x
    return V.to_num(x)


def _num_to_char(x, L):
    """Assignment of a number to a character variable: BESTw. (w = length, at most 32), right-aligned,
    like SAS; the value keeps its leading blanks."""
    w = min(max(L or 8, 1), 32)
    s = F.best(x, w).rjust(w) if not V.num_missing(x) else F.OPTIONS["missing"].rjust(w)
    return s[:L].rstrip(" ")
