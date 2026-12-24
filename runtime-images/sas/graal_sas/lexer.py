# SPDX-License-Identifier: Apache-2.0
"""Lexer of SAS statements (after the macro preprocessor). Written for graal: no grammar
taken from the legacy or from a third-party repository (docs/design/sas-port.md §6).

Formats (``date9.``, ``$20.``, ``8.2``) are not tokens: the parser reads them on demand
(``read_format``), because only the context says whether ``x.`` is a format."""

import re
from dataclasses import dataclass

from .errors import SasError

NAME_START = re.compile(r"[A-Za-z_]")
NAME_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
NUM_RE = re.compile(r"(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?")
FORMAT_RE = re.compile(r"(\$?[A-Za-z_][A-Za-z0-9_]*?\d*\.\d*|\$\d+\.\d*|\d+\.\d*)(?![A-Za-z0-9_])")
OPS = ["**", "||", "!!", "^=", "~=", "¬=", "<=", ">=", "=:", "<>", "><", "=", "<", ">", "+", "-", "*", "/",
       "(", ")", ",", ";", ":", "$", "&", "|", "^", "~", "¬", "@", "#", "{", "}", "[", "]", ".", "!", "?", "%"]


@dataclass
class Token:
    kind: str      # NAME, NUM, STR, MISSING, OP, EOF
    value: object
    pos: int
    end: int
    suffix: str = ""   # STR : d, dt, t, n, x
    space_before: bool = False

    def is_op(self, *ops):
        return self.kind == "OP" and self.value in ops

    def is_name(self, *names):
        return self.kind == "NAME" and (not names or self.value.upper() in names)

    @property
    def upper(self):
        return self.value.upper() if isinstance(self.value, str) else self.value


class Lexer:
    def __init__(self, text, line=None):
        self.text = text
        self.pos = 0
        self.line = line
        self._buf = []
        self.prev = None

    def error(self, msg):
        raise SasError(msg, self.line)

    def _skip_ws(self, p):
        t = self.text
        n = len(t)
        while p < n and t[p] in " \t\r\n\f":
            p += 1
        return p

    def _scan(self, p):
        t = self.text
        start0 = p
        p = self._skip_ws(p)
        space = p > start0
        n = len(t)
        if p >= n:
            return Token("EOF", None, p, p, space_before=space)
        c = t[p]
        if c in "'\"":
            q = c
            j = p + 1
            out = []
            while True:
                if j >= n:
                    self.error("Unterminated character string")
                if t[j] == q:
                    if j + 1 < n and t[j + 1] == q:
                        out.append(q)
                        j += 2
                        continue
                    j += 1
                    break
                out.append(t[j])
                j += 1
            suffix = ""
            m = re.match(r"(dt|d|t|n|x)(?![A-Za-z0-9_])", t[j:], re.I)
            if m:
                suffix = m.group(1).lower()
                j += len(suffix)
            return Token("STR", "".join(out), p, j, suffix, space)
        if NAME_START.match(c):
            m = NAME_RE.match(t, p)
            return Token("NAME", m.group(0), p, m.end(), space_before=space)
        if c.isdigit() or (c == "." and p + 1 < n and t[p + 1].isdigit()):
            m = NUM_RE.match(t, p)
            s = m.group(0)
            # "1-10" (columns) or "x1-x3": the parser takes care of it; here, a number.
            return Token("NUM", float(s), p, m.end(), space_before=space)
        if c == ".":
            # missing "." or special ".A" / "._" — unless stuck behind a name (lib.table)
            prev = self.prev
            glued = prev is not None and prev.end == p and prev.kind in ("NAME",)
            if not glued:
                m = re.match(r"\.([A-Za-z_])(?![A-Za-z0-9_])", t[p:])
                if m:
                    return Token("MISSING", m.group(1).upper(), p, p + 2, space_before=space)
                return Token("MISSING", "", p, p + 1, space_before=space)
        for op in OPS:
            if t.startswith(op, p):
                return Token("OP", op, p, p + len(op), space_before=space)
        self.error(f"Unexpected character '{c}'")

    def peek(self, k=0):
        while len(self._buf) <= k:
            start = self._buf[-1].end if self._buf else self.pos
            prev_save = self.prev
            if self._buf:
                self.prev = self._buf[-1]
            tok = self._scan(start)
            self.prev = prev_save
            self._buf.append(tok)
        return self._buf[k]

    def next(self):
        tok = self.peek()
        self._buf.pop(0)
        self.pos = tok.end
        self.prev = tok
        return tok

    def at_end(self):
        tok = self.peek()
        return tok.kind == "EOF" or tok.is_op(";")

    def accept_op(self, *ops):
        if self.peek().is_op(*ops):
            return self.next()
        return None

    def accept_name(self, *names):
        if self.peek().is_name(*names):
            return self.next()
        return None

    def expect_op(self, op):
        tok = self.next()
        if not tok.is_op(op):
            self.error(f"“{op}” expected, found “{self._show(tok)}”")
        return tok

    def expect_name(self, what="a name"):
        tok = self.next()
        if tok.kind != "NAME":
            self.error(f"{what} expected, found '{self._show(tok)}'")
        return tok.value

    def _show(self, tok):
        if tok.kind == "EOF":
            return "end of the statement"
        if tok.kind == "STR":
            return repr(tok.value)
        return str(tok.value if tok.kind != "MISSING" else "." + tok.value)

    def raw_pos(self):
        """The raw position of the next token (the buffer is emptied)."""
        p = self._buf[0].pos if self._buf else self._skip_ws(self.pos)
        return p

    def reset_to(self, p):
        self._buf = []
        self.pos = p

    def try_format(self):
        """Reads a format/informat (``date9.``, ``$char10.``, ``8.2``, ``$20.``) if there is one here."""
        p = self.raw_pos()
        m = FORMAT_RE.match(self.text, p)
        if not m:
            return None
        s = m.group(1)
        # "a.b" without digits after the dot is not a format if a name follows (lib.table)
        if re.match(r"^[A-Za-z_]\w*\.[A-Za-z_]", self.text[p:]):
            return None
        self.reset_to(m.end())
        self.prev = Token("FMT", s, p, m.end())
        return s

    def rest(self):
        p = self.raw_pos()
        return self.text[p:]

    def dsname(self):
        """A table name: ``lib.member`` or ``member`` (without the options)."""
        tok = self.next()
        if tok.kind == "STR" and tok.suffix == "":
            return tok.value  # quoted path
        if tok.kind != "NAME":
            self.error(f"Table name expected, found '{self._show(tok)}'")
        name = tok.value
        nxt = self.peek()
        if nxt.is_op(".") and nxt.pos == tok.end:
            self.next()
            n2 = self.next()
            if n2.kind != "NAME":
                self.error("Member name expected after the library")
            name = name + "." + n2.value
        return name


def split_statements(text):
    """Splits a text into statements (at the ";" outside strings). Returns [(text, start)]."""
    out = []
    i = 0
    start = 0
    n = len(text)
    q = None
    while i < n:
        c = text[i]
        if q:
            if c == q:
                if i + 1 < n and text[i + 1] == q:
                    i += 2
                    continue
                q = None
        elif c in "'\"":
            q = c
        elif c == ";":
            out.append((text[start:i], start))
            start = i + 1
        i += 1
    if text[start:].strip():
        out.append((text[start:], start))
    return out
