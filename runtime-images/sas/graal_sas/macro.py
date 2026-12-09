# SPDX-License-Identifier: Apache-2.0
"""Le préprocesseur macro : un langage TEXTUEL, exécuté avant le compilateur des étapes et entre elles.

Le texte du programme est d'abord découpé en nœuds (texte, appels, %LET, %IF, %DO, %MACRO…), puis
exécuté par un GÉNÉRATEUR : la session tire le texte instruction par instruction et exécute une étape
dès qu'elle est complète, AVANT de tirer la suite. C'est ce qui rend visible, à l'étape suivante, une
variable posée par CALL SYMPUT — y compris au milieu d'une macro (son exécution est suspendue pendant
que l'étape générée s'exécute, comme dans SAS).

Les fonctions de quotation (%STR, %NRSTR, %BQUOTE…) masquent les caractères spéciaux par des
caractères de la zone d'usage privé d'Unicode ; ils sont démasqués à la sortie, après le découpage en
instructions (un « ; » masqué ne termine donc pas une instruction)."""

import datetime as _dt
import math
import os
import re

from .errors import AbortProgram, SasError, Unsupported

# --- quotation ------------------------------------------------------------------------------------

_SPECIAL = "&%;'\",()=+-*/<>^~|# "
MASK = {c: chr(0xE000 + i) for i, c in enumerate(_SPECIAL)}
UNMASK = {v: k for k, v in MASK.items()}
_UNMASK_TABLE = str.maketrans(UNMASK)


def mask(s, chars=_SPECIAL):
    return "".join(MASK[c] if c in chars else c for c in s)


def unmask(s):
    return s.translate(_UNMASK_TABLE)


def is_masked(c):
    return "" <= c <= ""


NAME_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")

STATEMENT_KEYWORDS = {"LET", "PUT", "IF", "THEN", "ELSE", "DO", "END", "TO", "BY", "WHILE", "UNTIL", "MACRO",
                      "MEND", "GLOBAL", "LOCAL", "INCLUDE", "INC", "RETURN", "ABORT", "SYMDEL", "GOTO", "SYSEXEC",
                      "WINDOW", "DISPLAY", "INPUT", "SYSCALL", "COPY", "SYSLPUT", "SYSRPUT", "SYSMSTORECLEAR"}
UNSUPPORTED_STATEMENTS = {"GOTO", "SYSEXEC", "WINDOW", "DISPLAY", "INPUT", "SYSCALL", "COPY", "SYSLPUT",
                          "SYSRPUT", "SYSMSTORECLEAR"}
FUNCTIONS = {"EVAL", "SYSEVALF", "STR", "NRSTR", "QUOTE", "NRQUOTE", "BQUOTE", "NRBQUOTE", "SUPERQ", "UNQUOTE",
             "UPCASE", "QUPCASE", "LOWCASE", "QLOWCASE", "SUBSTR", "QSUBSTR", "SCAN", "QSCAN", "INDEX", "LENGTH",
             "SYSFUNC", "QSYSFUNC", "SYMEXIST", "SYMGLOBL", "SYMLOCAL", "SYSGET", "CMPRES", "QCMPRES", "LEFT",
             "QLEFT", "TRIM", "QTRIM", "VERIFY", "DATATYP", "SYSMACEXIST", "SYSMEXECNAME", "SYSPROD", "NRSTR"}
DATALINES_RE = re.compile(r"(datalines4|cards4|lines4|datalines|cards|lines)\s*;", re.I)


# --- nœuds ---------------------------------------------------------------------------------------

class Node:
    __slots__ = ("line",)


class Text(Node):
    __slots__ = ("text", "q")

    def __init__(self, text, q, line):
        self.text, self.q, self.line = text, q, line


class Call(Node):
    __slots__ = ("name", "args")

    def __init__(self, name, args, line):
        self.name, self.args, self.line = name, args, line


class Stmt(Node):
    __slots__ = ("kind", "a", "b", "c", "d", "e")

    def __init__(self, kind, line, a=None, b=None, c=None, d=None, e=None):
        self.kind, self.line, self.a, self.b, self.c, self.d, self.e = kind, line, a, b, c, d, e


class Datalines:
    """Les lignes brutes d'un DATALINES/CARDS : jamais traitées par le préprocesseur."""

    def __init__(self, lines, four, line):
        self.lines, self.four, self.line = lines, four, line


class MacroDef:
    def __init__(self, name, params, body, parmbuff, minoperator, mindelimiter):
        self.name = name.upper()
        self.params = params      # [(nom, défaut brut, est_mot_clé)]
        self.body = body
        self.parmbuff = parmbuff
        self.minoperator = minoperator
        self.mindelimiter = mindelimiter


# --- analyse en nœuds ----------------------------------------------------------------------------

class MacroParser:
    def __init__(self, src, mode="open", line=1):
        self.src = src
        self.i = 0
        self.n = len(src)
        self.mode = mode
        self.line0 = line
        self.q = None
        self.stmt_start = True

    def line_at(self, i):
        return self.line0 + self.src.count("\n", 0, i)

    def error(self, msg, i=None):
        raise SasError(msg, self.line_at(self.i if i is None else i))

    def parse_all(self):
        nodes, stop = self.parse_seq(set())
        if stop:
            self.error(f"%{stop} sans instruction ouvrante")
        return nodes

    def _peek_word(self, j):
        m = NAME_RE.match(self.src, j)
        return m.group(0).upper() if m else None

    def parse_seq(self, stops, stop_at_semicolon=False, in_dquote_only=False):
        """Nœuds jusqu'à un mot-clé de ``stops`` (rendu) ou un « ; » (consommé) si demandé."""
        nodes = []
        buf = []
        buf_start = self.i
        buf_q = self.q
        src, n = self.src, self.n

        def flush():
            nonlocal buf, buf_start, buf_q
            if buf:
                nodes.append(Text("".join(buf), buf_q, self.line_at(buf_start)))
            buf = []
            buf_start = self.i
            buf_q = self.q

        while self.i < n:
            c = src[self.i]
            if self.q == "'":
                buf.append(c)
                self.i += 1
                if c == "'":
                    if self.i < n and src[self.i] == "'":
                        buf.append("'")
                        self.i += 1
                    else:
                        self.q = None
                continue
            if self.q == '"':
                if c == '"':
                    buf.append(c)
                    self.i += 1
                    if self.i < n and src[self.i] == '"':
                        buf.append('"')
                        self.i += 1
                    else:
                        self.q = None
                    continue
                if c == "%" and self.i + 1 < n and NAME_RE.match(src, self.i + 1):
                    word = self._peek_word(self.i + 1)
                    flush()
                    nodes.append(self._parse_call(word))
                    buf_start, buf_q = self.i, self.q
                    continue
                buf.append(c)
                self.i += 1
                continue
            # hors chaîne
            if c == "/" and src.startswith("/*", self.i):
                end = src.find("*/", self.i + 2)
                if end < 0:
                    self.error("Commentaire /* non terminé")
                buf.append(" ")
                self.i = end + 2
                continue
            if self.stmt_start and c in " \t\r\n":
                buf.append(c)
                self.i += 1
                continue
            if self.stmt_start and c == "*":
                end = src.find(";", self.i)
                if end < 0:
                    end = n - 1
                self.i = end + 1
                continue
            if self.stmt_start and self.mode == "open":
                m = DATALINES_RE.match(src, self.i)
                if m and (self.i == 0 or not (src[self.i - 1].isalnum() or src[self.i - 1] == "_")):
                    buf.append(m.group(0))
                    self.i = m.end()
                    flush()
                    nodes.append(self._parse_datalines(m.group(1).endswith("4")))
                    buf_start, buf_q = self.i, self.q
                    self.stmt_start = True
                    continue
            if self.stmt_start and self.mode == "macro" and stop_at_semicolon is False:
                m = DATALINES_RE.match(src, self.i)
                if m and (self.i == 0 or not (src[self.i - 1].isalnum() or src[self.i - 1] == "_")):
                    raise Unsupported("DATALINES dans une macro", self.line_at(self.i))
            if c in "'\"":
                self.q = c
                buf.append(c)
                self.i += 1
                self.stmt_start = False
                continue
            if c == ";":
                if stop_at_semicolon:
                    flush()
                    self.i += 1
                    self.stmt_start = True
                    return nodes, None
                buf.append(c)
                self.i += 1
                self.stmt_start = True
                continue
            if c == "%":
                if self.i + 1 < n and src[self.i + 1] == "*":
                    end = src.find(";", self.i)
                    self.i = (end + 1) if end >= 0 else n
                    continue
                if self.i + 1 < n and NAME_RE.match(src, self.i + 1):
                    word = self._peek_word(self.i + 1)
                    if word in stops:
                        flush()
                        self.i += 1 + len(word)
                        return nodes, word
                    if word in STATEMENT_KEYWORDS:
                        flush()
                        node = self._parse_statement(word)
                        if node is not None:
                            nodes.append(node)
                        buf_start, buf_q = self.i, self.q
                        self.stmt_start = True
                        continue
                    # étiquette « %nom: »
                    j = self.i + 1 + len(word)
                    if j < n and src[j] == ":" and self.stmt_start:
                        raise Unsupported("%GOTO et les étiquettes de macro", self.line_at(self.i))
                    flush()
                    nodes.append(self._parse_call(word))
                    buf_start, buf_q = self.i, self.q
                    self.stmt_start = False
                    continue
            buf.append(c)
            self.i += 1
            if c not in " \t\r\n":
                self.stmt_start = False
        flush()
        if stop_at_semicolon:
            return nodes, None
        return nodes, None

    def _skip_ws(self):
        while self.i < self.n and self.src[self.i] in " \t\r\n":
            self.i += 1

    def _skip_ws_comments(self):
        while True:
            self._skip_ws()
            if self.src.startswith("/*", self.i):
                end = self.src.find("*/", self.i + 2)
                if end < 0:
                    return
                self.i = end + 2
                continue
            return

    def _parse_call(self, word):
        start = self.i
        self.i += 1 + len(word)
        args = None
        if self.i < self.n and self.src[self.i] == "(":
            args = self._raw_parens()
        return Call(word, args, self.line_at(start))

    def _raw_parens(self):
        """Le texte brut entre parenthèses appariées (guillemets et échappements %( %) %' %" respectés)."""
        src, n = self.src, self.n
        assert src[self.i] == "("
        depth = 0
        j = self.i
        q = None
        start = j + 1
        while j < n:
            c = src[j]
            if c == "%" and j + 1 < n and src[j + 1] in "()'\"%":
                j += 2
                continue
            if q:
                if c == q:
                    q = None
            elif c in "'\"":
                q = c
            elif c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
                if depth == 0:
                    self.i = j + 1
                    return src[start:j]
            j += 1
        self.error("Parenthèse non fermée dans un appel de macro")

    def _raw_until_semicolon(self):
        src = self.src
        j = self.i
        q = None
        depth = 0
        while j < self.n:
            c = src[j]
            if c == "%" and j + 1 < self.n and src[j + 1] in "()'\"%;":
                j += 2
                continue
            if q:
                if c == q:
                    q = None
            elif c in "'\"":
                q = c
            elif c == "(":
                depth += 1
            elif c == ")":
                depth -= 1
            elif c == ";" and depth <= 0:
                raw = src[self.i:j]
                self.i = j + 1
                return raw
            j += 1
        raw = src[self.i:]
        self.i = self.n
        return raw

    def _sub(self, raw, line):
        p = MacroParser(raw, "macro", line)
        p.stmt_start = False
        nodes, stop = p.parse_seq(set())
        return nodes

    def _parse_statement(self, word):
        line = self.line_at(self.i)
        self.i += 1 + len(word)
        if word in UNSUPPORTED_STATEMENTS:
            raise Unsupported(f"%{word}", line)
        if word == "LET":
            self._skip_ws()
            eq = self._find_top("=")
            if eq < 0:
                self.error("%LET sans « = »")
            name_raw = self.src[self.i:eq]
            self.i = eq + 1
            save_ss = self.stmt_start
            self.stmt_start = False
            value, _ = self.parse_seq(set(), stop_at_semicolon=True)
            self.stmt_start = save_ss
            return Stmt("LET", line, self._sub(name_raw, line), value)
        if word == "PUT":
            self.stmt_start = False
            value, _ = self.parse_seq(set(), stop_at_semicolon=True)
            return Stmt("PUT", line, value)
        if word in ("GLOBAL", "LOCAL"):
            raw = self._raw_until_semicolon()
            return Stmt(word, line, self._sub(raw, line))
        if word == "SYMDEL":
            raw = self._raw_until_semicolon()
            return Stmt("SYMDEL", line, self._sub(raw, line))
        if word in ("INCLUDE", "INC"):
            raw = self._raw_until_semicolon()
            return Stmt("INCLUDE", line, self._sub(raw, line))
        if word == "RETURN":
            self._raw_until_semicolon()
            return Stmt("RETURN", line)
        if word == "ABORT":
            self._raw_until_semicolon()
            return Stmt("ABORT", line)
        if word == "IF":
            self.stmt_start = False
            cond, stop = self.parse_seq({"THEN"})
            if stop != "THEN":
                self.error("%IF sans %THEN", )
            then = self._parse_action()
            else_ = None
            save = self.i
            self._skip_ws_comments()
            if self.src[self.i:self.i + 5].upper() == "%ELSE" and not (
                    self.i + 5 < self.n and (self.src[self.i + 5].isalnum() or self.src[self.i + 5] == "_")):
                self.i += 5
                else_ = self._parse_action()
            else:
                self.i = save
            return Stmt("IF", line, cond, then, else_)
        if word == "DO":
            return self._parse_do(line)
        if word == "MACRO":
            return self._parse_macro(line)
        if word in ("THEN", "ELSE", "END", "MEND", "TO", "BY", "WHILE", "UNTIL"):
            self.error(f"%{word} inattendu")
        raise Unsupported(f"%{word}", line)

    def _find_top(self, ch):
        j = self.i
        while j < self.n and self.src[j] not in ";":
            if self.src[j] == ch:
                return j
            j += 1
        return -1

    def _parse_action(self):
        self._skip_ws()
        if self.src[self.i:self.i + 3].upper() == "%DO":
            k = self.i + 3
            while k < self.n and self.src[k] in " \t\r\n":
                k += 1
            if k < self.n and self.src[k] == ";":
                line = self.line_at(self.i)
                self.i = k + 1
                self.stmt_start = True
                body, stop = self.parse_seq({"END"})
                if stop != "END":
                    self.error("%DO sans %END")
                self._expect_semicolon()
                return [Stmt("DO", line, "block", body)]
        if self.i < self.n and self.src[self.i] == "%":
            word = self._peek_word(self.i + 1)
            if word in STATEMENT_KEYWORDS and word not in ("THEN", "ELSE", "END", "MEND", "TO", "BY"):
                node = self._parse_statement(word)
                return [node] if node is not None else []
        self.stmt_start = False
        save_ss = self.stmt_start
        nodes, _ = self.parse_seq(set(), stop_at_semicolon=True)
        # une action qui est elle-même une instruction macro (%let…) a déjà consommé son « ; »
        self.stmt_start = save_ss
        return nodes

    def _expect_semicolon(self):
        self._skip_ws()
        if self.i < self.n and self.src[self.i] == ";":
            self.i += 1
        self.stmt_start = True

    def _parse_do(self, line):
        self._skip_ws()
        header = self._raw_until_semicolon()
        h = header.strip()
        self.stmt_start = True
        body, stop = self.parse_seq({"END"})
        if stop != "END":
            self.error("%DO sans %END", )
        self._expect_semicolon()
        if not h:
            return Stmt("DO", line, "block", body)
        m = re.match(r"^%(while|until)\s*\((.*)\)\s*$", h, re.I | re.S)
        if m:
            return Stmt("DO", line, m.group(1).lower(), body, self._sub(m.group(2), line))
        m = re.match(r"^(.*?)=(.*?)%to\b(.*?)(?:%by\b(.*))?$", h, re.I | re.S)
        if not m:
            self.error(f"%DO mal formé : {h}")
        var, start, stop_, by = m.groups()
        return Stmt("DO", line, "iter", body, self._sub(var, line), self._sub(start, line),
                    (self._sub(stop_, line), self._sub(by, line) if by else None))

    def _parse_macro(self, line):
        self._skip_ws()
        header = self._raw_until_semicolon()
        m = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*(\((.*)\))?\s*(/(.*))?$", header, re.S)
        if not m:
            self.error(f"%MACRO mal formé : {header}")
        name = m.group(1)
        params = []
        if m.group(3) is not None and m.group(3).strip():
            for p in _split_top(m.group(3)):
                p = p.strip()
                if "=" in p:
                    k, _, v = p.partition("=")
                    params.append((k.strip().upper(), v.strip(), True))
                else:
                    params.append((p.upper(), None, False))
        opts = (m.group(5) or "").upper()
        parmbuff = "PARMBUFF" in opts or "PBUFF" in opts
        minop = "MINOPERATOR" in opts and "NOMINOPERATOR" not in opts
        md = re.search(r"MINDELIMITER\s*=\s*'(.)'", m.group(5) or "", re.I)
        save_mode = self.mode
        self.mode = "macro"
        self.stmt_start = True
        body, stop = self.parse_seq({"MEND"})
        self.mode = save_mode
        if stop != "MEND":
            self.error(f"%MACRO {name} sans %MEND")
        # %mend [nom] ;
        self._raw_until_semicolon()
        self.stmt_start = True
        return Stmt("MACRO", line, MacroDef(name, params, body, parmbuff, minop, md.group(1) if md else " "))

    def _parse_datalines(self, four):
        src = self.src
        line = self.line_at(self.i)
        nl = src.find("\n", self.i)
        if nl < 0:
            self.i = self.n
            return Datalines([], four, line)
        j = nl + 1
        lines = []
        while j < self.n:
            k = src.find("\n", j)
            if k < 0:
                k = self.n
            ln = src[j:k].rstrip("\r")
            if four:
                if ln.startswith(";;;;"):
                    j = k + 1
                    break
            elif ";" in ln:
                j = k + 1
                break
            lines.append(ln)
            j = k + 1
        self.i = min(j, self.n)
        return Datalines(lines, four, line)


def _pieces(text, q):
    """Découpe un texte après chaque « ; » hors chaîne : [(morceau, état de guillemet au début, début)]."""
    out = []
    start = 0
    q0 = q
    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if q:
            if c == q:
                q = None
        elif c in "'\"":
            q = c
        elif c == ";":
            out.append((text[start:i + 1], q0, start))
            start = i + 1
            q0 = q
        i += 1
    if start < n:
        out.append((text[start:], q0, start))
    return out


def _split_top(s, sep=","):
    """Découpe aux virgules de premier niveau (parenthèses et guillemets respectés, masques ignorés)."""
    out = []
    depth = 0
    q = None
    cur = []
    i = 0
    while i < len(s):
        c = s[i]
        if c == "%" and i + 1 < len(s) and s[i + 1] in "()'\",%":
            cur.append(s[i:i + 2])
            i += 2
            continue
        if q:
            if c == q:
                q = None
        elif c in "'\"":
            q = c
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        elif c == sep and depth == 0:
            out.append("".join(cur))
            cur = []
            i += 1
            continue
        cur.append(c)
        i += 1
    out.append("".join(cur))
    return out


# --- %EVAL ---------------------------------------------------------------------------------------

_EVAL_OPS = ["**", "^=", "~=", "<=", ">=", "=", "<", ">", "+", "-", "*", "/", "(", ")", "&", "|", "^", "~", "#"]
_EVAL_WORDS = {"AND": "&", "OR": "|", "NOT": "^", "EQ": "=", "NE": "^=", "LT": "<", "LE": "<=", "GT": ">",
               "GE": ">=", "IN": "#"}


def _eval_tokens(s, minop):
    toks = []
    i = 0
    n = len(s)
    cur = []

    def push_operand():
        if cur:
            text = "".join(cur).strip()
            if text:
                toks.append(("V", text))
        cur.clear()

    while i < n:
        c = s[i]
        if c in " \t\r\n":
            # un mot opérateur isolé ?
            cur.append(c)
            i += 1
            continue
        matched = None
        for op in _EVAL_OPS:
            if s.startswith(op, i):
                matched = op
                break
        if matched == "#" and not minop:
            matched = None
        if matched:
            push_operand()
            toks.append(("O", matched))
            i += len(matched)
            continue
        m = NAME_RE.match(s, i)
        if m and (i == 0 or not (s[i - 1].isalnum() or s[i - 1] in "_.")):
            w = m.group(0).upper()
            if w in _EVAL_WORDS and (w != "IN" or minop):
                after = m.end()
                if after >= n or not (s[after].isalnum() or s[after] == "_"):
                    push_operand()
                    toks.append(("O", _EVAL_WORDS[w]))
                    i = after
                    continue
            cur.append(m.group(0))
            i = m.end()
            continue
        cur.append(c)
        i += 1
    push_operand()
    return toks


class _EvalParser:
    PREC = [("|",), ("&",), ("=", "^=", "~=", "<", "<=", ">", ">=", "#"), ("+", "-"), ("*", "/")]

    def __init__(self, toks, floating, delim):
        self.t = toks
        self.i = 0
        self.floating = floating
        self.delim = delim

    def peek(self):
        return self.t[self.i] if self.i < len(self.t) else (None, None)

    def parse(self):
        v = self.expr(0)
        if self.i < len(self.t):
            raise SasError(f"Expression %EVAL invalide près de « {self.t[self.i][1]} »")
        return v

    def expr(self, level):
        if level == len(self.PREC):
            return self.unary()
        left = self.expr(level + 1)
        while True:
            k, v = self.peek()
            if k == "O" and v in self.PREC[level]:
                self.i += 1
                if v == "#":
                    # IN : liste de valeurs séparées par le délimiteur
                    k2, rhs = self.peek()
                    self.i += 1
                    items = [x.strip() for x in str(rhs).split(self.delim) if x.strip()]
                    left = 1 if any(self._cmp(left, it) == 0 for it in items) else 0
                    continue
                right = self.expr(level + 1)
                left = self.apply(v, left, right)
            else:
                return left

    def unary(self):
        k, v = self.peek()
        if k == "O" and v in ("^", "~"):
            self.i += 1
            x = self.unary()
            return 0 if self._num(x, True) else 1
        if k == "O" and v in ("-", "+"):
            self.i += 1
            x = self._num(self.unary())
            return -x if v == "-" else x
        return self.power()

    def power(self):
        base = self.atom()
        k, v = self.peek()
        if k == "O" and v == "**":
            self.i += 1
            exp = self.unary()
            return self._num(base) ** self._num(exp)
        return base

    def atom(self):
        k, v = self.peek()
        if k is None or (k == "O" and v in ("=", "^=", "~=", "<", "<=", ">", ">=", "#", "&", "|", ")")):
            # opérande vide : « %if &x = %then », « %scan(…) ne »
            return ""
        if k == "O" and v == "(":
            self.i += 1
            x = self.expr(0)
            if self.peek() != ("O", ")"):
                raise SasError("Parenthèse manquante dans %EVAL")
            self.i += 1
            return x
        if k == "O":
            raise SasError(f"Opérateur inattendu dans %EVAL : {v}")
        self.i += 1
        return v

    def _parse_number(self, x):
        if isinstance(x, (int, float)):
            return x
        s = unmask(str(x)).strip()
        if re.fullmatch(r"[+-]?\d+", s):
            return int(s)
        if self.floating and re.fullmatch(r"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?", s):
            return float(s)
        if re.fullmatch(r"[0-9A-Fa-f]+[xX]", s):
            return int(s[:-1], 16)
        return None

    def _num(self, x, logical=False):
        v = self._parse_number(x)
        if v is None:
            if logical:
                raise SasError(f"Opérande caractère trouvé là où un opérande numérique est requis : {unmask(str(x))}")
            raise SasError(f"Opérande caractère trouvé dans %EVAL là où un nombre est requis : {unmask(str(x))}")
        return v

    def _cmp(self, a, b):
        na, nb = self._parse_number(a), self._parse_number(b)
        if na is not None and nb is not None:
            return (na > nb) - (na < nb)
        sa, sb = unmask(str(a)).strip(), unmask(str(b)).strip()
        return (sa > sb) - (sa < sb)

    def apply(self, op, a, b):
        if op in ("+", "-", "*", "/"):
            x, y = self._num(a), self._num(b)
            if op == "+":
                return x + y
            if op == "-":
                return x - y
            if op == "*":
                return x * y
            if y == 0:
                raise SasError("Division par zéro dans %EVAL")
            if self.floating:
                return x / y
            return int(x / y)
        if op == "&":
            return 1 if (self._num(a, True) and self._num(b, True)) else 0
        if op == "|":
            return 1 if (self._num(a, True) or self._num(b, True)) else 0
        c = self._cmp(a, b)
        return int({"=": c == 0, "^=": c != 0, "~=": c != 0, "<": c < 0, "<=": c <= 0, ">": c > 0,
                    ">=": c >= 0}[op])


def macro_eval(text, floating=False, minop=False, delim=" "):
    toks = _eval_tokens(text, minop)
    if not toks:
        raise SasError("Expression %EVAL vide")
    v = _EvalParser(toks, floating, delim).parse()
    if isinstance(v, str):
        # une valeur seule : un entier, sinon une erreur (comme %EVAL(abc))
        n = _EvalParser([], floating, delim)._parse_number(v)
        if n is None:
            raise SasError(f"Opérande caractère trouvé dans %EVAL là où un nombre est requis : {unmask(v)}")
        v = n
    return v


def fmt_eval_result(v):
    if isinstance(v, float):
        if v.is_integer() and abs(v) < 1e15:
            return str(int(v))
        return repr(v)
    return str(v)


# --- exécution -----------------------------------------------------------------------------------

class Scope:
    def __init__(self, name, macro=None):
        self.name = name
        self.vars = {}
        self.macro = macro


class MacroProcessor:
    def __init__(self, session):
        self.session = session
        self.log = session.log
        self.globals = Scope("GLOBAL")
        self.stack = []          # portées locales actives (la plus interne en dernier)
        self.macros = {}
        self.line = 1
        self.include_dirs = []
        now = _dt.datetime.now()
        self.set_auto(now)

    # symboles
    def set_auto(self, now):
        g = self.globals.vars
        g["SYSDATE9"] = now.strftime("%d%b%Y").upper()
        g["SYSDATE"] = now.strftime("%d%b%y").upper()
        g["SYSDAY"] = now.strftime("%A")
        g["SYSTIME"] = now.strftime("%H:%M")
        g["SYSUSERID"] = os.environ.get("USER", "graal")
        g["SYSJOBID"] = str(os.getpid())
        g["SYSSCP"] = "LIN X64"
        g["SYSSCPL"] = "Linux"
        g["SYSVER"] = "9.4"   # niveau de langage visé par le sous-ensemble publié, pas un produit
        g["SYSVLONG"] = "graal-sas"
        g["SYSERR"] = "0"
        g["SYSCC"] = "0"
        g["SYSLAST"] = "_NULL_"
        g["SYSDSN"] = "_NULL_"
        g["SYSPARM"] = os.environ.get("GRAAL_SAS_SYSPARM", "")
        g["SQLOBS"] = "0"
        g["SQLRC"] = "0"
        g["SYSNOBS"] = "0"
        g["SYSMACRONAME"] = ""

    def lookup(self, name):
        name = name.upper()
        for sc in reversed(self.stack):
            if name in sc.vars:
                return sc.vars[name]
        if name == "SYSMACRONAME":
            return self.stack[-1].macro if self.stack else ""
        return self.globals.vars.get(name)

    def exists(self, name):
        return self.lookup(name) is not None

    def let(self, name, value):
        name = name.upper()
        if not NAME_RE.fullmatch(name):
            raise SasError(f"Nom de variable macro invalide : {unmask(name)}", self.line)
        for sc in reversed(self.stack):
            if name in sc.vars:
                sc.vars[name] = value
                return
        if name in self.globals.vars or not self.stack:
            self.globals.vars[name] = value
        else:
            self.stack[-1].vars[name] = value

    def symput(self, name, value):
        """CALL SYMPUT : la variable existante la plus locale, sinon la table locale non vide la plus
        interne, sinon la table globale."""
        name = name.strip().upper()
        if not NAME_RE.fullmatch(name):
            raise SasError(f"CALL SYMPUT : nom de variable macro invalide « {name} »")
        for sc in reversed(self.stack):
            if name in sc.vars:
                sc.vars[name] = value
                return
        if name in self.globals.vars:
            self.globals.vars[name] = value
            return
        for sc in reversed(self.stack):
            if sc.vars:
                sc.vars[name] = value
                return
        self.globals.vars[name] = value

    # exécution des nœuds
    def run(self, nodes):
        for node in nodes:
            if isinstance(node, Text):
                self.line = node.line
                if ";" not in node.text:
                    yield self.resolve_refs(node.text, node.q)
                    continue
                # une instruction à la fois : une étape s'exécute avant que la suite ne soit résolue
                for piece, q, off in _pieces(node.text, node.q):
                    self.line = node.line + node.text.count("\n", 0, off)
                    yield self.resolve_refs(piece, q)
            elif isinstance(node, Call):
                self.line = node.line
                yield from self.call(node)
            elif isinstance(node, Datalines):
                yield node
            elif isinstance(node, Stmt):
                self.line = node.line
                yield from self.statement(node)
            else:  # pragma: no cover
                raise SasError(f"nœud inconnu {node!r}")

    def expand(self, nodes):
        out = []
        for chunk in self.run(nodes):
            if isinstance(chunk, Datalines):
                raise Unsupported("DATALINES dans un texte macro", self.line)
            out.append(chunk)
        return "".join(out)

    def expand_raw(self, raw, line=None):
        p = MacroParser(raw, "macro", line or self.line)
        p.stmt_start = False
        nodes, _ = p.parse_seq(set())
        return self.expand(nodes)

    def resolve_refs(self, text, q=None):
        if "&" not in text:
            return text
        for _ in range(50):
            out = []
            i = 0
            n = len(text)
            rescan = False
            while i < n:
                c = text[i]
                if q == "'":
                    out.append(c)
                    if c == "'":
                        q = None
                    i += 1
                    continue
                if c == "'" and q is None:
                    q = "'"
                    out.append(c)
                    i += 1
                    continue
                if c == '"':
                    q = None if q == '"' else '"'
                    out.append(c)
                    i += 1
                    continue
                if c == "&" and i + 1 < n and text[i + 1] == "=" and NAME_RE.match(text, i + 2):
                    m = NAME_RE.match(text, i + 2)
                    val = self.lookup(m.group(0))
                    out.append(f"{m.group(0).upper()}={'' if val is None else val}")
                    i = m.end()
                    continue
                if c == "&":
                    j = i
                    while j < n and text[j] == "&":
                        j += 1
                    amps = j - i
                    m = NAME_RE.match(text, j)
                    if not m:
                        out.append(text[i:j])
                        i = j
                        continue
                    if amps >= 2:
                        out.append("&" * (amps // 2))
                        if amps % 2 == 0:
                            i = j
                            rescan = True
                            continue
                    name = m.group(0)
                    val = self.lookup(name)
                    end = m.end()
                    if val is None:
                        self.log.warning(f"Référence symbolique apparente {name.upper()} non résolue.")
                        out.append("&" + name)
                        if end < n and text[end] == ".":
                            out.append(".")
                            end += 1
                        i = end
                        continue
                    if end < n and text[end] == ".":
                        end += 1
                    out.append(val)
                    if "&" in val:
                        rescan = True
                    i = end
                    continue
                out.append(c)
                i += 1
            text = "".join(out)
            q = None
            if not rescan:
                return text
        raise SasError("Résolution récursive de variables macro (plus de 50 passes)", self.line)

    def statement(self, st):
        k = st.kind
        if k == "LET":
            name = unmask(self.expand(st.a)).strip()
            value = self.expand(st.b).strip(" \t\r\n")
            self.let(name, value)
            return
        if k == "PUT":
            text = unmask(self.expand(st.a)).strip()
            self.put(text)
            return
        if k in ("GLOBAL", "LOCAL"):
            names = unmask(self.expand(st.a)).split()
            for nm in names:
                nm = nm.upper()
                if k == "GLOBAL":
                    self.globals.vars.setdefault(nm, "")
                else:
                    if not self.stack:
                        raise SasError("%LOCAL hors d'une macro", st.line)
                    self.stack[-1].vars.setdefault(nm, "")
            return
        if k == "SYMDEL":
            for nm in unmask(self.expand(st.a)).split():
                self.globals.vars.pop(nm.upper(), None)
            return
        if k == "IF":
            cond = self.expand(st.a)
            v = macro_eval(cond, minop=self._minop(), delim=self._delim())
            branch = st.b if v else st.c
            if branch:
                yield from self.run(branch)
            return
        if k == "DO":
            yield from self.do(st)
            return
        if k == "MACRO":
            self.macros[st.a.name] = st.a
            return
        if k == "INCLUDE":
            target = unmask(self.expand(st.a)).strip()
            yield from self.include(target, st.line)
            return
        if k == "RETURN":
            raise _MacroReturn()
        if k == "ABORT":
            raise AbortProgram()
        raise SasError(f"instruction macro inconnue {k}", st.line)

    def _minop(self):
        for sc in reversed(self.stack):
            m = self.macros.get(sc.macro or "")
            if m:
                return m.minoperator
        return False

    def _delim(self):
        for sc in reversed(self.stack):
            m = self.macros.get(sc.macro or "")
            if m:
                return m.mindelimiter
        return " "

    def do(self, st):
        mode = st.a
        body = st.b
        if mode == "block":
            yield from self.run(body)
            return
        guard = 0
        if mode == "while":
            while macro_eval(self.expand(st.c), minop=self._minop(), delim=self._delim()):
                yield from self.run(body)
                guard += 1
                if guard > 1_000_000:
                    raise SasError("%DO %WHILE : plus d'un million de tours", st.line)
            return
        if mode == "until":
            while True:
                yield from self.run(body)
                guard += 1
                if macro_eval(self.expand(st.c), minop=self._minop(), delim=self._delim()):
                    return
                if guard > 1_000_000:
                    raise SasError("%DO %UNTIL : plus d'un million de tours", st.line)
        var = unmask(self.expand(st.c)).strip()
        start = macro_eval(self.expand(st.d))
        stop_nodes, by_nodes = st.e
        stop = macro_eval(self.expand(stop_nodes))
        by = macro_eval(self.expand(by_nodes)) if by_nodes else 1
        if by == 0:
            raise SasError("%DO : l'incrément %BY vaut 0", st.line)
        i = start
        self.let(var, str(i))
        while (by > 0 and i <= stop) or (by < 0 and i >= stop):
            yield from self.run(body)
            cur = self.lookup(var)
            i = macro_eval(cur) + by
            self.let(var, str(i))
            guard += 1
            if guard > 1_000_000:
                raise SasError("%DO : plus d'un million de tours", st.line)

    def include(self, target, line):
        path = self.session.resolve_include(target)
        try:
            with open(path, encoding="utf-8", errors="replace") as f:
                src = f.read()
        except OSError as e:
            raise SasError(f"%INCLUDE : impossible de lire « {target} » ({e.strerror})", line)
        self.log.note(f"%INCLUDE de {path}")
        nodes = MacroParser(src, "open", 1).parse_all()
        yield from self.run(nodes)

    def put(self, text):
        up = text.upper()
        if up in ("_ALL_", "_USER_", "_GLOBAL_", "_LOCAL_", "_AUTOMATIC_"):
            rows = []
            if up in ("_ALL_", "_USER_", "_LOCAL_"):
                for sc in reversed(self.stack):
                    for k, v in sc.vars.items():
                        rows.append(f"{sc.macro or 'LOCAL'} {k} {unmask(v)}")
            if up in ("_ALL_", "_USER_", "_GLOBAL_"):
                for k, v in self.globals.vars.items():
                    if not k.startswith("SYS") and k not in ("SQLOBS", "SQLRC"):
                        rows.append(f"GLOBAL {k} {unmask(v)}")
            if up in ("_ALL_", "_AUTOMATIC_"):
                for k, v in self.globals.vars.items():
                    if k.startswith("SYS") or k in ("SQLOBS", "SQLRC"):
                        rows.append(f"AUTOMATIC {k} {unmask(v)}")
            for r in rows:
                self.log.raw(r)
            return
        self.log.raw(text)

    # appels de macro et fonctions
    def call(self, node):
        name = node.name.upper()
        if name in self.macros:
            yield from self.invoke(self.macros[name], node.args, node.line)
            return
        if name in FUNCTIONS:
            yield self.function(name, node.args, node.line)
            return
        path = self.session.find_autocall(name)
        if path is not None:
            # autocall : le fichier est compilé une fois (il définit la macro), puis la macro est appelée
            self.log.note(f"Macro {name} compilée depuis la bibliothèque d'autocall : {path}")
            yield from self.include(f"'{path}'", node.line)
            if name in self.macros:
                yield from self.invoke(self.macros[name], node.args, node.line)
                return
            raise SasError(f"Le fichier d'autocall {path} ne définit pas la macro {name}", node.line)
        if name in AUTOCALL:
            yield AUTOCALL[name](self, node.args, node.line)
            return
        self.log.warning(f"Appel apparent de la macro {name} non résolu.")
        yield "%" + node.name + (f"({node.args})" if node.args is not None else "")

    def invoke(self, mdef, args_raw, line):
        scope = Scope(mdef.name, mdef.name)
        pos = [p for p in mdef.params if not p[2]]
        for pname, default, is_kw in mdef.params:
            scope.vars[pname] = self.expand_raw(default, line).strip() if (is_kw and default) else ""
        if args_raw is not None:
            expanded = self.expand_raw(args_raw, line)
            if mdef.parmbuff:
                scope.vars["SYSPBUFF"] = "(" + expanded + ")"
            parts = _split_top(expanded) if expanded.strip() or mdef.params else []
            if len(parts) == 1 and not parts[0].strip() and not mdef.params:
                parts = []
            ipos = 0
            for part in parts:
                m = re.match(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$", part, re.S)
                if m and any(p[0] == m.group(1).upper() for p in mdef.params):
                    scope.vars[m.group(1).upper()] = m.group(2).strip()
                    continue
                if ipos >= len(pos):
                    if mdef.parmbuff:
                        continue
                    if not part.strip() and ipos == 0:
                        continue
                    raise SasError(f"Plus de paramètres positionnels que n'en définit la macro {mdef.name}", line)
                scope.vars[pos[ipos][0]] = part.strip()
                ipos += 1
        self.stack.append(scope)
        try:
            yield from self.run(mdef.body)
        except _MacroReturn:
            pass
        finally:
            self.stack.pop()

    def function(self, name, args_raw, line):
        if args_raw is None:
            if name == "SYSMEXECNAME":
                return ""
            raise SasError(f"%{name} exige des arguments entre parenthèses", line)
        if name in ("STR", "NRSTR"):
            return self._quote_raw(args_raw, resolve=(name == "STR"), line=line)
        if name == "SUPERQ":
            v = self.lookup(args_raw.strip())
            if v is None:
                self.log.warning(f"Référence symbolique apparente {args_raw.strip().upper()} non résolue.")
                return ""
            return mask(unmask(v))
        expanded = self.expand_raw(args_raw, line)
        if name in ("QUOTE", "NRQUOTE", "BQUOTE", "NRBQUOTE"):
            return mask(unmask(expanded))
        if name == "UNQUOTE":
            return unmask(expanded)
        if name in ("EVAL", "SYSEVALF"):
            parts = _split_top(expanded)
            if name == "EVAL":
                return fmt_eval_result(macro_eval(parts[0], minop=self._minop(), delim=self._delim()))
            v = macro_eval(parts[0], floating=True)
            conv = parts[1].strip().upper() if len(parts) > 1 else ""
            if conv == "BOOLEAN":
                return "1" if v else "0"
            if conv == "CEIL":
                return str(math.ceil(v))
            if conv == "FLOOR":
                return str(math.floor(v))
            if conv == "INTEGER":
                return str(int(v))
            return fmt_eval_result(float(v) if not isinstance(v, int) else v)
        if name in ("SYSFUNC", "QSYSFUNC"):
            r = self.session.sysfunc(expanded, line)
            return mask(r) if name == "QSYSFUNC" else r
        args = [a if i == 0 else a.strip(" \t\r\n") for i, a in enumerate(_split_top(expanded))]
        q = name.startswith("Q") and name not in ("QUOTE",)
        base = name[1:] if q and name[1:] in ("UPCASE", "LOWCASE", "SUBSTR", "SCAN", "CMPRES", "LEFT", "TRIM") else name
        a0 = unmask(args[0]) if args else ""
        if base == "UPCASE":
            r = a0.upper()
        elif base == "LOWCASE":
            r = a0.lower()
        elif base == "SUBSTR":
            pos = macro_eval(args[1])
            ln = macro_eval(args[2]) if len(args) > 2 and args[2].strip() else None
            if pos < 1 or pos > len(a0) + (1 if ln == 0 else 0):
                raise SasError("%SUBSTR : position hors de la chaîne", line)
            r = a0[pos - 1:] if ln is None else a0[pos - 1:pos - 1 + ln]
        elif base == "SCAN":
            n = macro_eval(args[1])
            delims = unmask(args[2]) if len(args) > 2 else " .<(+&!$*);^-/,%|"
            words = [w for w in re.split("[" + re.escape(delims) + "]+", a0) if w != ""]
            if n < 0:
                n = len(words) + n + 1
            r = words[n - 1] if 1 <= n <= len(words) else ""
        elif base == "INDEX":
            r = str(a0.find(unmask(args[1])) + 1)
        elif base == "LENGTH":
            r = str(len(a0))
        elif base == "VERIFY":
            chars = unmask(args[1])
            r = "0"
            for i, ch in enumerate(a0):
                if ch not in chars:
                    r = str(i + 1)
                    break
        elif base == "CMPRES":
            r = re.sub(r"\s+", " ", a0).strip()
        elif base == "LEFT":
            r = a0.lstrip()
        elif base == "TRIM":
            r = a0.rstrip()
        elif base == "SYMEXIST":
            r = "1" if self.exists(a0.strip()) else "0"
        elif base == "SYMGLOBL":
            r = "1" if a0.strip().upper() in self.globals.vars else "0"
        elif base == "SYMLOCAL":
            r = "1" if any(a0.strip().upper() in sc.vars for sc in self.stack) else "0"
        elif base == "SYSGET":
            v = os.environ.get(a0.strip())
            if v is None:
                self.log.warning(f"%SYSGET : la variable d'environnement {a0.strip()} n'existe pas.")
                v = ""
            r = v
        elif base == "DATATYP":
            r = "NUMERIC" if re.fullmatch(r"\s*[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?\s*", a0) else "CHAR"
        elif base == "SYSMACEXIST":
            r = "1" if a0.strip().upper() in self.macros else "0"
        elif base == "SYSPROD":
            r = "0"
        else:
            raise Unsupported(f"%{name}", line)
        return mask(r) if q else r

    def _quote_raw(self, raw, resolve, line):
        # échappements %' %" %( %) %% d'abord
        out = []
        i = 0
        while i < len(raw):
            c = raw[i]
            if c == "%" and i + 1 < len(raw) and raw[i + 1] in "'\"()%":
                out.append(MASK[raw[i + 1]] if raw[i + 1] in MASK else raw[i + 1])
                i += 2
                continue
            out.append(c)
            i += 1
        text = "".join(out)
        if resolve:
            text = self.expand_raw(text, line)
        return mask(text) if resolve else mask(text)


class _MacroReturn(Exception):
    pass


def _autocall_cmpres(mp, args, line):
    return mp.function("CMPRES", args, line)


def _autocall_left(mp, args, line):
    return mp.function("LEFT", args, line)


def _autocall_trim(mp, args, line):
    return mp.function("TRIM", args, line)


AUTOCALL = {"CMPRES": _autocall_cmpres, "LEFT": _autocall_left, "TRIM": _autocall_trim,
            "QCMPRES": lambda mp, a, l: mp.function("QCMPRES", a, l),
            "QLEFT": lambda mp, a, l: mp.function("QLEFT", a, l),
            "QTRIM": lambda mp, a, l: mp.function("QTRIM", a, l),
            "VERIFY": lambda mp, a, l: mp.function("VERIFY", a, l),
            "DATATYP": lambda mp, a, l: mp.function("DATATYP", a, l),
            "LOWCASE": lambda mp, a, l: mp.function("LOWCASE", a, l)}
