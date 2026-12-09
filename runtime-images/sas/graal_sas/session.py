# SPDX-License-Identifier: Apache-2.0
"""La session : enchaîne préprocesseur macro → découpage en instructions → étapes, et tient l'état
global (bibliothèques, références de fichiers, options, titres, listing, code de sortie).

Après une ERROR, les étapes suivantes ne sont plus exécutées (le préprocesseur continue, comme le mode
« vérification de syntaxe » de SAS en lot) et le code de sortie vaut 2."""

import datetime as _dt
import json
import os
import re
import time
import traceback

from . import __version__
from . import formats as F
from . import values as V
from .datastep import DataStep
from .dataset import apply_output_options
from .errors import (EXIT_CRASH, EXIT_ERROR, EXIT_OK, EXIT_UNSUPPORTED, AbortProgram, SasError, StopStep,
                     Unsupported)
from .lexer import Lexer, split_statements
from .libraries import (ConcatLibrary, FsLibrary, IcebergLibrary, PostgresLibrary, WorkLibrary, s3_filesystem)
from .log import Log
from .macro import Datalines, MacroParser, MacroProcessor, unmask
from .procs import KNOWN_UNSUPPORTED, get_proc

BANNER = (f"graal-sas {__version__} — exécution d'un sous-ensemble publié du langage SAS ; "
          "SAS est une marque de SAS Institute Inc.")

GLOBAL_STATEMENTS = {"TITLE", "FOOTNOTE", "OPTIONS", "OPTION", "LIBNAME", "FILENAME", "ODS", "X", "ENDSAS",
                     "RUN", "QUIT", "DM", "SYSTASK", "WAITFOR", "PAGE", "SKIP", "ENDRSUBMIT", "RSUBMIT", "SIGNON",
                     "SIGNOFF", "CAS", "CASLIB", "GOPTIONS", "AXIS", "SYMBOL", "LEGEND", "PATTERN", "MISSING",
                     "LOCK", "SASFILE", "%INCLUDE"}
for _i in range(1, 11):
    GLOBAL_STATEMENTS.add(f"TITLE{_i}")
    GLOBAL_STATEMENTS.add(f"FOOTNOTE{_i}")

SAFE_OPTIONS = {"CENTER", "NOCENTER", "DATE", "NODATE", "NUMBER", "NONUMBER", "LS", "LINESIZE", "PS", "PAGESIZE",
                "MPRINT", "NOMPRINT", "MLOGIC", "NOMLOGIC", "SYMBOLGEN", "NOSYMBOLGEN", "SOURCE", "NOSOURCE",
                "SOURCE2", "NOSOURCE2", "NOTES", "NONOTES", "FULLSTIMER", "NOFULLSTIMER", "STIMER", "NOSTIMER",
                "COMPRESS", "VALIDVARNAME", "MSGLEVEL", "ERRORS", "MERROR", "NOMERROR", "SERROR", "NOSERROR",
                "QUOTELENMAX", "NOQUOTELENMAX", "DKRICOND", "DKROCOND", "THREADS", "NOTHREADS", "CPUCOUNT",
                "SORTSIZE", "LABEL", "NOLABEL", "VARLENCHK", "MCOMPILENOTE", "FORMCHAR", "BYLINE", "NOBYLINE",
                "PAGENO", "SKIP", "MAUTOSOURCE", "NOMAUTOSOURCE", "XWAIT", "NOXWAIT", "XSYNC", "NOXSYNC", "BUFSIZE",
                "OVP", "NOOVP", "SPOOL", "NOSPOOL", "MPRINTNEST", "MLOGICNEST", "NOMPRINTNEST", "NOMLOGICNEST",
                "DETAILS", "NODETAILS", "FMTSEARCH", "MEXECNOTE", "NOMEXECNOTE", "MSYMTABMAX", "MVARSIZE",
                "SYMBOLGENNEST", "IMPLMAC", "NOIMPLMAC", "CARDIMAGE", "NOCARDIMAGE", "LINESIZE", "REPLACE",
                "NOFMTERR", "FMTERR", "MINOPERATOR", "NOMINOPERATOR", "MINDELIMITER", "WORKTERM", "NOWORKTERM",
                "SASAUTOS", "APPEND", "INSERT", "NOMAUTOLOCDISPLAY", "MAUTOLOCDISPLAY", "MRECALL", "NOMRECALL"}
SEMANTIC_OPTIONS = {"OBS", "FIRSTOBS", "MISSING", "YEARCUTOFF"}


class Session:
    def __init__(self, program_path=None, work_dir=None, out_dir=None, files_dir=None, secrets_path=None,
                 log=None, echo_listing=True, dump_work=None):
        self.log = log or Log()
        self.program_path = program_path
        self.program_dir = os.path.dirname(os.path.abspath(program_path)) if program_path else os.getcwd()
        self.out_dir = out_dir or os.environ.get("GRAAL_SAS_OUT", "/workspace/out")
        self.files_dir = files_dir or os.environ.get("GRAAL_SAS_FILES", "/workspace/files")
        self.secrets_path = secrets_path or os.environ.get("GRAAL_SAS_SECRETS", "/workspace/secrets/unseal.properties")
        self.work = WorkLibrary()
        self.libs = {"WORK": self.work}
        self.filerefs = {}
        self.options = {"OBS": None, "FIRSTOBS": 1}
        self.titles = {}
        self.footnotes = {}
        self.listing = []
        self.sasautos = []
        from .ods import Ods
        self.ods = Ods(self)
        self.echo_listing = echo_listing
        self.last_table = None
        self.data_counter = 0
        self.macro = MacroProcessor(self)
        self.execute_queue = []
        self.exit_code = EXIT_OK
        self.syntax_check = False
        self.steps = []
        self.files_open = {}
        self._secrets = None
        self.dump_work = dump_work
        F.CATALOG.formats.clear()
        F.CATALOG.informats.clear()
        F.OPTIONS["missing"] = "."
        F.OPTIONS["yearcutoff"] = 1940

    # --- secrets, chemins -------------------------------------------------------------------------
    def job_secrets(self):
        if self._secrets is None:
            self._secrets = {}
            if os.path.exists(self.secrets_path):
                with open(self.secrets_path, encoding="utf-8") as f:
                    for line in f:
                        line = line.rstrip("\n")
                        if not line or line.startswith("#") or "=" not in line:
                            continue
                        k, _, v = line.partition("=")
                        self._secrets[k.strip()] = v
        return self._secrets

    def _candidates(self, path):
        if os.path.isabs(path):
            return [path]
        # le répertoire courant d'abord, comme SAS (chemin relatif = relatif au processus) : dans graal, c'est
        # /workspace, où arrivent les fichiers du job (bibliothèques) ; le programme, lui, est monté ailleurs
        # (/etc/graal-sas) et `libname x '.'` doit désigner les fichiers du projet, pas ce montage
        return [os.path.abspath(path), os.path.join(self.program_dir, path), os.path.join(self.files_dir, path),
                os.path.join(self.out_dir, path)]

    def resolve_include(self, target):
        t = target.strip()
        if t[:1] in "'\"":
            t = t[1:-1]
        elif t.upper() in self.filerefs:
            t = self.filerefs[t.upper()]
        for c in self._candidates(t):
            if os.path.exists(c):
                return c
        return self._candidates(t)[0]

    def resolve_input(self, path, fileref, line):
        if fileref is not None:
            p = self.filerefs.get(str(fileref).upper())
            if p is None:
                raise SasError(f"La référence de fichier {fileref} n'est pas définie (FILENAME).", line)
            path = p
        for c in self._candidates(str(path)):
            if os.path.exists(c):
                return c
        raise SasError(f"Fichier introuvable : {path}", line)

    def resolve_output(self, path, fileref, line):
        if fileref is not None:
            p = self.filerefs.get(str(fileref).upper())
            if p is None:
                raise SasError(f"La référence de fichier {fileref} n'est pas définie (FILENAME).", line)
            path = p
        path = str(path)
        if not os.path.isabs(path):
            os.makedirs(self.out_dir, exist_ok=True)
            path = os.path.join(self.out_dir, path)
        return path

    # --- tables -----------------------------------------------------------------------------------
    def split_name(self, name):
        if "." in name:
            lib, _, member = name.partition(".")
            return lib.upper(), member
        return "WORK", name

    def qualify(self, name):
        lib, member = self.split_name(name)
        return f"{lib}.{member.upper()}"

    def library(self, lib):
        lib = lib.upper()
        if lib not in self.libs:
            raise SasError(f"La bibliothèque {lib} n'est pas affectée (LIBNAME).")
        return self.libs[lib]

    def get_table(self, name, line=None):
        if name.upper() == "_LAST_":
            if self.last_table is None:
                raise SasError("_LAST_ : aucune table n'a encore été créée", line)
            name = self.last_table
        if name[:1] in "'\"" or "/" in name:
            raise Unsupported("Une table désignée par un chemin entre guillemets", line)
        lib, member = self.split_name(name)
        try:
            return self.library(lib).get(member)
        except SasError as e:
            if e.line is None:
                e.line = line
            raise

    def next_data_name(self):
        self.data_counter += 1
        return f"WORK.DATA{self.data_counter}"

    def store(self, name, table, opts, line, note=True):
        t = apply_output_options(table, opts or {}, self, line)
        lib, member = self.split_name(name)
        self.library(lib).put(member, t)
        self.last_table = f"{lib}.{member.upper()}"
        self.macro.globals.vars["SYSLAST"] = self.last_table
        self.macro.globals.vars["SYSNOBS"] = str(t.nobs)
        if note:
            self.log.note(f"La table {lib}.{member.upper()} contient {t.nobs} observations et "
                          f"{len(t.columns)} variables.")
        return t

    def call_execute(self, text):
        self.execute_queue.append(text)

    # --- listing et fichiers ----------------------------------------------------------------------
    def listing_write(self, lines, proc=None):
        lines = self.ods.emit(getattr(proc, "name", "DATA") if proc is not None else "DATA", lines)
        if not self.ods.listing:
            return
        block = []
        for k in sorted(self.titles):
            if self.titles[k]:
                block.append(self.titles[k].center(80).rstrip())
        if block:
            block.append("")
        block.extend(lines)
        foot = [self.footnotes[k] for k in sorted(self.footnotes) if self.footnotes[k]]
        if foot:
            block.append("")
            block.extend(foot)
        self.listing.extend(block + [""])
        if self.echo_listing:
            name = f"PROC {proc.name}" if proc is not None and hasattr(proc, "name") else "DATA"
            self.log.raw(f"---- listing : {name} ----")
            for ln in block:
                self.log.raw(ln)
            self.log.raw("---- fin du listing ----")

    def put_line(self, dest, text, step):
        kind, val, opts = dest
        if kind == "log":
            self.log.raw(text)
            return
        if kind == "print":
            self.listing.append(text)
            if self.echo_listing:
                self.log.raw(text)
            return
        path = self.resolve_output(val if kind == "path" else None, val if kind == "fileref" else None, None)
        fh = self.files_open.get(path)
        if fh is None:
            mode = "a" if (opts or {}).get("MOD") else "w"
            fh = open(path, mode, encoding="utf-8")
            self.files_open[path] = fh
        fh.write(text + "\n")

    def close_files(self):
        for fh in self.files_open.values():
            fh.close()
        self.files_open = {}

    # --- %SYSFUNC ---------------------------------------------------------------------------------
    def sysfunc(self, text, line):
        from .functions import call_by_name
        from .macro import _split_top
        parts = _split_top(text)
        call = unmask(parts[0]).strip()
        fmt = unmask(parts[1]).strip() if len(parts) > 1 else None
        m = re.match(r"^([A-Za-z_][A-Za-z0-9_]*)\s*\((.*)\)\s*$", call, re.S)
        if not m:
            raise SasError(f"%SYSFUNC : appel de fonction attendu, trouvé « {call} »", line)
        fname = m.group(1).upper()
        raw_args = [a.strip() for a in _split_top(m.group(2))] if m.group(2).strip() else []
        args = []
        for a in raw_args:
            a2 = unmask(a)
            if re.fullmatch(r"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?", a2.strip()):
                args.append(float(a2))
            else:
                args.append(a2)
        special = self._sysfunc_special(fname, args, line)
        if special is not None:
            value, rtype = special
        else:
            if fname in ("PUTN", "PUTC", "PUT"):
                spec = F.check_format(str(args[1]).strip(), line)
                value, rtype = F.format_value(args[0] if fname != "PUTN" else V.to_num(args[0]), spec).strip(), "C"
            elif fname in ("INPUTN", "INPUTC", "INPUT"):
                spec = F.parse_spec(str(args[1]).strip())
                value = F.informat_value(str(args[0]), spec)
                rtype = "C" if spec.is_char else "N"
            else:
                value, rtype = call_by_name(fname, args)
        if fmt:
            return F.format_value(value, F.check_format(fmt, line)).strip()
        if rtype == "N" or isinstance(value, float):
            return F.best(value, 32) if not V.num_missing(value) else "."
        return str(value)

    def _sysfunc_special(self, fname, args, line):
        if fname == "ENVLEN":
            v = os.environ.get(str(args[0]).strip())
            return (-1.0 if v is None else float(len(v))), "N"
        if fname == "SYSGET":
            k = str(args[0]).strip()
            v = os.environ.get(k)
            if v is None:
                self.log.warning(f"SYSGET : la variable d'environnement {k} n'existe pas.")
                return "", "C"
            return v, "C"
        if fname == "EXIST":
            name = str(args[0]).strip()
            lib, member = self.split_name(name)
            ok = lib in self.libs and self.libs[lib].exists(member)
            return (1.0 if ok else 0.0), "N"
        if fname == "FILEEXIST":
            p = str(args[0]).strip()
            return (1.0 if any(os.path.exists(c) for c in self._candidates(p)) else 0.0), "N"
        if fname == "FEXIST":
            p = self.filerefs.get(str(args[0]).strip().upper())
            return (1.0 if p and os.path.exists(p) else 0.0), "N"
        if fname == "OPEN":
            name = str(args[0]).strip()
            try:
                t = self.get_table(name, line)
            except SasError:
                return 0.0, "N"
            self._dsids = getattr(self, "_dsids", {})
            dsid = float(len(self._dsids) + 1)
            self._dsids[dsid] = t
            return dsid, "N"
        if fname == "CLOSE":
            getattr(self, "_dsids", {}).pop(float(args[0]), None)
            return 0.0, "N"
        if fname in ("ATTRN", "ATTRC", "VARNUM", "VARNAME", "VARTYPE", "VARLEN", "VARFMT", "VARLABEL"):
            t = getattr(self, "_dsids", {}).get(float(args[0]))
            if t is None:
                raise SasError(f"%SYSFUNC({fname}) : identifiant de table invalide", line)
            if fname == "ATTRN":
                a = str(args[1]).strip().upper()
                if a in ("NOBS", "NLOBS", "NLOBSF", "ANOBS"):
                    return float(t.nobs), "N"
                if a == "NVARS":
                    return float(len(t.columns)), "N"
                raise Unsupported(f"%SYSFUNC(ATTRN(…, {a}))", line)
            if fname == "ATTRC":
                a = str(args[1]).strip().upper()
                if a == "LABEL":
                    return (t.label or ""), "C"
                raise Unsupported(f"%SYSFUNC(ATTRC(…, {a}))", line)
            if fname == "VARNUM":
                c = t._index.get(str(args[1]).strip().upper())
                return float(c + 1 if c is not None else 0), "N"
            idx = int(float(args[1])) - 1
            if idx < 0 or idx >= len(t.columns):
                raise SasError(f"%SYSFUNC({fname}) : numéro de variable invalide", line)
            c = t.columns[idx]
            return {"VARNAME": (c.name, "C"), "VARTYPE": ("C" if c.is_char else "N", "C"),
                    "VARLEN": (float(c.length), "N"), "VARFMT": (c.format or "", "C"),
                    "VARLABEL": (c.label or "", "C")}[fname]
        if fname == "PATHNAME":
            ref = str(args[0]).strip().upper()
            if ref == "WORK":
                if getattr(self, "_work_path", None) is None:
                    import tempfile
                    self._work_path = tempfile.mkdtemp(prefix="graal-sas-work-")
                return self._work_path, "C"
            if ref in self.libs and hasattr(self.libs[ref], "path"):
                return self.libs[ref].path, "C"
            if ref in self.filerefs:
                return self.filerefs[ref], "C"
            return "", "C"
        if fname == "GETOPTION":
            o = str(args[0]).strip().upper()
            v = self.options.get(o)
            return ("" if v is None else str(v)), "C"
        return None

    # --- exécution --------------------------------------------------------------------------------
    def run_text(self, text):
        start = time.time()
        self.log.raw(BANNER)
        text = text.replace("\ufeff", "")
        try:
            nodes = MacroParser(text, "open", 1).parse_all()
        except SasError as e:
            self._fail(e)
            return self.finish(start)
        try:
            self._loop(self.macro.run(nodes))
        except AbortProgram as a:
            self.log.error("Le programme a été arrêté (ABORT ou %ABORT).")
            self.exit_code = max(self.exit_code, a.code)
        except SasError as e:
            self._fail(e)
        except Exception as e:  # noqa: BLE001 — panne du moteur : code 1, jamais un faux vert
            self.log.error(f"Erreur interne de graal-sas : {type(e).__name__}: {e}")
            for ln in traceback.format_exc().splitlines()[-12:]:
                self.log.raw("    " + ln)
            self.exit_code = EXIT_CRASH
        finally:
            self.close_files()
        return self.finish(start)

    def _fail(self, e):
        if isinstance(e, Unsupported):
            self.log.error(e.message, e.line)
            if self.exit_code in (EXIT_OK,):
                self.exit_code = EXIT_UNSUPPORTED
        else:
            self.log.error(e.message, e.line)
            if self.exit_code == EXIT_OK:
                self.exit_code = EXIT_ERROR
        if not self.syntax_check:
            self.syntax_check = True
            self.log.note("La suite du programme est lue sans être exécutée (une ERROR est survenue).")

    def _statements(self, chunks):
        """Découpe le flux de texte macro-résolu en instructions : (texte, ligne, datalines)."""
        buf = ""
        q = None
        scanned = 0
        pending_dl = None
        it = iter(chunks)
        while True:
            if self.execute_queue:
                queued = self.execute_queue
                self.execute_queue = []
                sub_nodes = MacroParser("\n".join(queued), "open", self.macro.line).parse_all()
                yield from self._statements(self.macro.run(sub_nodes))
                continue
            try:
                chunk = next(it)
            except StopIteration:
                break
            if isinstance(chunk, Datalines):
                if pending_dl is not None:
                    yield (pending_dl[0], pending_dl[1], chunk)
                    pending_dl = None
                continue
            buf += chunk
            line = self.macro.line
            i = scanned
            start = 0
            while i < len(buf):
                c = buf[i]
                if q:
                    if c == q:
                        q = None
                elif c in "'\"":
                    q = c
                elif c == ";":
                    stmt = unmask(buf[start:i])
                    start = i + 1
                    if pending_dl is not None:
                        yield pending_dl
                        pending_dl = None
                    s = stmt.strip()
                    word = s.split(None, 1)[0].upper() if s else ""
                    if word in ("DATALINES", "CARDS", "LINES", "DATALINES4", "CARDS4", "LINES4") and \
                            len(s.split()) == 1:
                        pending_dl = (stmt, line)
                    else:
                        yield (stmt, line, None)
                i += 1
            buf = buf[start:]
            scanned = len(buf)
        if pending_dl is not None:
            yield (pending_dl[0], pending_dl[1], None)
        if buf.strip():
            yield (unmask(buf), self.macro.line, None)

    def _loop(self, chunks):
        step = None   # ("DATA", (texte, ligne), [instructions]) | ("PROC", proc)
        for text, line, dl in self._statements(chunks):
            s = text.strip()
            if not s:
                if step and step[0] == "DATA":
                    step[2].append((text, line, dl))
                continue
            lx = Lexer(s, line)
            first = lx.peek()
            word = first.upper if first.kind == "NAME" else (first.value if first.kind == "OP" else "")
            if word == "DATA" and not (lx.peek(1).is_op("=")):
                self._end_step(step)
                step = ("DATA", (s, line), [])
                continue
            if word == "PROC":
                self._end_step(step)
                step = self._start_proc(s, line)
                continue
            if word in ("RUN", "QUIT"):
                cancel = "CANCEL" in s.upper().split()
                if step and step[0] == "PROC" and step[1] is not None and step[1].interactive and word == "RUN":
                    self._proc_add(step, s, line, dl)
                    continue
                if cancel:
                    self.log.note("RUN CANCEL : l'étape n'est pas exécutée.")
                    step = None
                    continue
                self._end_step(step)
                step = None
                continue
            if word == "ENDSAS":
                self._end_step(step)
                step = None
                self.log.note("ENDSAS : fin du programme.")
                return
            # une affectation à une variable qui porte le nom d'une instruction globale (x = 1 ; title = …) : dans
            # l'étape DATA, et dans un bloc COMPUTE de PROC REPORT, ce n'est pas l'instruction globale
            assign_like = step is not None and (
                (step[0] == "DATA" and (lx.peek(1).is_op("=", "+", "{", "[") or
                                        (lx.peek(1).is_op("(") and word == "X")))
                or (step[0] == "PROC" and lx.peek(1).is_op("=")))
            if word in GLOBAL_STATEMENTS and not assign_like:
                if step is not None and step[0] == "PROC" and word in ("TITLE", "FOOTNOTE") and False:
                    pass
                self._global(s, line, word)
                continue
            if step is None:
                if self.syntax_check:
                    continue
                if word.startswith("%"):
                    raise SasError(f"Instruction macro inconnue « {s[:40]} »", line)
                raise SasError(f"Instruction hors d'une étape : « {s[:60]} »", line)
            if step[0] == "DATA":
                step[2].append((text, line, dl))
                if dl is not None:
                    # DATALINES termine l'étape
                    self._end_step(step)
                    step = None
            else:
                self._proc_add(step, s, line, dl)
        self._end_step(step)

    def _start_proc(self, s, line):
        lx = Lexer(s, line)
        lx.next()
        name = lx.expect_name("Nom de procédure").upper()
        if self.syntax_check:
            return ("PROC", None, name)
        try:
            if name in KNOWN_UNSUPPORTED:
                raise Unsupported(f"PROC {name}", line)
            cls = get_proc(name)
            self.log.source(line, s + ";") if False else None
            proc = cls(self, lx, line)
            return ("PROC", proc, name)
        except SasError as e:
            if e.line is None:
                e.line = line
            self._fail(e)
            return ("PROC", None, name)

    def _proc_add(self, step, s, line, dl):
        proc = step[1]
        if proc is None or self.syntax_check:
            return
        try:
            proc.add(s, line, dl)
        except SasError as e:
            if e.line is None:
                e.line = line
            self._fail(e)
            step_list = list(step)
            step_list[1] = None

    def _end_step(self, step):
        if step is None:
            return
        if self.syntax_check:
            what = "DATA" if step[0] == "DATA" else f"PROC {step[2]}"
            self.log.note(f"L'étape {what} n'a pas été exécutée en raison d'erreurs.")
            return
        t0 = time.time()
        if step[0] == "DATA":
            data_text, data_line = step[1]
            ds = DataStep(self, (data_text, data_line), step[2])
            try:
                ds.compile()
                created = ds.run()
                ds.report_notes()
                for name, table in created:
                    self.store(name, table, {}, data_line)
                if not created:
                    self.log.note(f"L'étape DATA _NULL_ a exécuté {ds.iterations - 1 if ds.readers else 1} itération(s).")
                self.steps.append({"type": "DATA", "line": data_line, "outputs": [n for n, _ in created],
                                   "seconds": round(time.time() - t0, 3)})
                self.macro.globals.vars["SYSERR"] = "0"
            except SasError as e:
                if e.line is None:
                    e.line = data_line
                ds.report_notes()
                self.macro.globals.vars["SYSERR"] = "1012"
                self._fail(e)
                self.steps.append({"type": "DATA", "line": data_line, "error": e.message})
            finally:
                self.close_files()
            return
        proc = step[1]
        if proc is None:
            return
        try:
            proc.finish()
            self.steps.append({"type": f"PROC {proc.name}", "line": proc.line, "seconds": round(time.time() - t0, 3)})
            self.macro.globals.vars["SYSERR"] = "0"
        except SasError as e:
            if e.line is None:
                e.line = proc.line
            self.macro.globals.vars["SYSERR"] = "1012"
            self._fail(e)
            self.steps.append({"type": f"PROC {proc.name}", "line": proc.line, "error": e.message})

    # --- instructions globales --------------------------------------------------------------------
    def _global(self, s, line, word):
        if self.syntax_check and word not in ("TITLE", "FOOTNOTE"):
            return
        try:
            self._global_inner(s, line, word)
        except SasError as e:
            if e.line is None:
                e.line = line
            self._fail(e)

    def _global_inner(self, s, line, word):
        lx = Lexer(s, line)
        lx.next()
        w = word
        if w.startswith("TITLE") or w.startswith("FOOTNOTE"):
            base = "TITLE" if w.startswith("TITLE") else "FOOTNOTE"
            n = int(w[len(base):] or 1)
            target = self.titles if base == "TITLE" else self.footnotes
            parts = []
            while not lx.at_end():
                t = lx.next()
                if t.kind == "STR":
                    parts.append(t.value)
                elif t.kind == "NAME" and lx.peek().is_op("="):
                    lx.next()
                    lx.next()
                else:
                    parts.append(str(t.value))
            for k in list(target):
                if k >= n:
                    del target[k]
            if parts:
                target[n] = " ".join(parts)
            return
        if w in ("OPTIONS", "OPTION"):
            return self._options(lx, line)
        if w == "LIBNAME":
            return self._libname(lx, line)
        if w == "FILENAME":
            return self._filename(lx, line)
        if w == "ODS":
            return self.ods.statement(lx, line)
        if w in ("PAGE", "SKIP", "GOPTIONS", "AXIS", "SYMBOL", "LEGEND", "PATTERN"):
            return
        if w == "MISSING":
            raise Unsupported("L'instruction MISSING (valeurs manquantes spéciales en lecture)", line)
        raise Unsupported(f"L'instruction {w}", line)

    def _options(self, lx, line):
        while not lx.at_end():
            t = lx.next()
            if t.kind != "NAME":
                raise SasError("OPTIONS : nom d'option attendu", line)
            o = t.upper
            if o not in SAFE_OPTIONS and o not in SEMANTIC_OPTIONS:
                raise Unsupported(f"L'option système {o}", line)
            if lx.accept_op("="):
                if o == "SASAUTOS":
                    self.sasautos = self._autocall_dirs(lx, line)
                    continue
                if o in ("APPEND", "INSERT"):
                    # APPEND=(SASAUTOS=…) / INSERT=(SASAUTOS=…) : ajout en fin / en tête de la liste
                    lx.expect_op("(")
                    sub = lx.expect_name("Option").upper()
                    lx.expect_op("=")
                    if sub != "SASAUTOS":
                        raise Unsupported(f"OPTIONS {o}=({sub}=…)", line)
                    dirs = self._autocall_dirs(lx, line)
                    lx.expect_op(")")
                    self.sasautos = (self.sasautos + dirs) if o == "APPEND" else (dirs + self.sasautos)
                    continue
                if lx.accept_op("("):
                    while not lx.accept_op(")"):
                        lx.next()
                    continue
                v = lx.next()
                val = v.value
                if o == "OBS":
                    self.options["OBS"] = None if str(val).upper() == "MAX" else int(val)
                elif o == "FIRSTOBS":
                    self.options["FIRSTOBS"] = int(val)
                elif o == "MISSING":
                    F.OPTIONS["missing"] = str(val)[:1] if str(val) else " "
                elif o == "YEARCUTOFF":
                    F.OPTIONS["yearcutoff"] = int(val)
                elif o == "VALIDVARNAME" and str(val).upper() not in ("V7", "ANY", "UPCASE"):
                    raise Unsupported(f"VALIDVARNAME={val}", line)
                else:
                    self.options[o] = val
            else:
                if o in ("MAUTOSOURCE", "NOMAUTOSOURCE"):
                    self.options["MAUTOSOURCE"] = o == "MAUTOSOURCE"
                if o in ("NOFMTERR",):
                    self.options["NOFMTERR"] = True
                if o == "MINOPERATOR":
                    self.options["MINOPERATOR"] = True

    def _autocall_dirs(self, lx, line):
        """Les bibliothèques d'autocall : chemins entre guillemets, références de fichier, ou la bibliothèque
        SASAUTOS de SAS (sans objet ici). Un chemin relatif se résout comme un %INCLUDE."""
        items = []
        if lx.accept_op("("):
            while not lx.accept_op(")"):
                if lx.accept_op(","):
                    continue
                items.append(lx.next())
        else:
            items.append(lx.next())
        dirs = []
        for t in items:
            if t.kind == "STR":
                p = t.value
            elif t.kind == "NAME" and t.upper == "SASAUTOS":
                continue
            elif t.kind == "NAME" and t.upper in self.filerefs:
                p = self.filerefs[t.upper]
            else:
                raise SasError(f"SASAUTOS : « {t.value} » n'est ni un chemin ni une référence de fichier", line)
            found = [c for c in self._candidates(p) if os.path.isdir(c)]
            if not found:
                raise SasError(f"SASAUTOS : le répertoire « {p} » n'existe pas", line)
            dirs.append(found[0])
        return dirs

    def find_autocall(self, name):
        """Le fichier <nom>.sas d'une macro d'autocall (nom en minuscules, comme SAS sous Unix)."""
        if not self.options.get("MAUTOSOURCE", True):
            return None
        for d in self.sasautos:
            for cand in (name.lower() + ".sas", name.upper() + ".sas", name + ".sas"):
                p = os.path.join(d, cand)
                if os.path.isfile(p):
                    return p
        return None

    def _libname(self, lx, line):
        ref = lx.expect_name("Nom de bibliothèque").upper()
        if ref == "_ALL_":
            for name, lib in self.libs.items():
                self.log.note(f"Bibliothèque {name} : moteur {lib.engine}")
            return
        if len(ref) > 8:
            raise SasError(f"Nom de bibliothèque trop long (8 caractères au plus) : {ref}", line)
        t = lx.peek()
        if t.is_name("CLEAR"):
            if ref == "WORK":
                raise SasError("La bibliothèque WORK ne se libère pas", line)
            self.libs.pop(ref, None)
            self.log.note(f"La bibliothèque {ref} est libérée.")
            return
        if t.is_name("LIST"):
            lib = self.library(ref)
            self.log.note(f"Bibliothèque {ref} : moteur {lib.engine}, tables : {', '.join(lib.members())}")
            return
        engine = None
        if t.kind == "NAME":
            engine = lx.next().upper
        path = None
        if lx.peek().kind == "STR":
            path = lx.next().value
        elif lx.peek().is_op("(") and engine is None:
            # concaténation de bibliothèques déjà affectées : LIBNAME x (a b …) ; des chemins entre
            # guillemets dans la liste restent hors liste
            lx.next()
            members = []
            while not lx.accept_op(")"):
                if lx.accept_op(","):
                    continue
                t2 = lx.next()
                if t2.kind != "NAME":
                    raise Unsupported("LIBNAME avec une concaténation de chemins", line)
                members.append(self.library(t2.value))
            if not members:
                raise SasError(f"LIBNAME {ref} ( ) : au moins une bibliothèque attendue", line)
            if not lx.at_end():
                raise Unsupported("LIBNAME concaténée avec des options", line)
            if ref == "WORK":
                raise Unsupported("LIBNAME WORK (réaffecter la bibliothèque de travail)", line)
            self.libs[ref] = ConcatLibrary(ref, members)
            self.log.note(f"La bibliothèque {ref} est affectée (concaténation de "
                          f"{', '.join(m.name for m in members)}).")
            return
        elif lx.peek().is_op("("):
            raise Unsupported("LIBNAME avec une concaténation de chemins", line)
        opts = {}
        while not lx.at_end():
            k = lx.expect_name("Option de LIBNAME").upper()
            if lx.accept_op("="):
                v = lx.next()
                opts[k] = v.value if v.kind != "NUM" else (str(int(v.value)) if float(v.value).is_integer() else str(v.value))
            else:
                opts[k] = True
        if ref == "WORK":
            raise Unsupported("LIBNAME WORK (réaffecter la bibliothèque de travail)", line)
        eng = engine or "BASE"
        readonly = str(opts.get("ACCESS", "")).upper() == "READONLY"
        if eng in ("BASE", "V9", "V8", "V7", "V6", "PARQUET"):
            if path is None:
                raise SasError(f"LIBNAME {ref} : chemin attendu", line)
            if path.startswith("s3://"):
                lib = FsLibrary(ref, path[5:], s3_filesystem(opts, self), readonly, self.log)
                lib.engine = "S3"
            else:
                p = path
                if not os.path.isabs(p):
                    found = [c for c in self._candidates(p) if os.path.isdir(c)]
                    p = found[0] if found else os.path.join(self.out_dir, p)
                if not os.path.isdir(p) and not readonly:
                    try:
                        os.makedirs(p, exist_ok=True)
                    except OSError as e:
                        raise SasError(f"LIBNAME {ref} : le répertoire {p} ne peut pas être créé ({e.strerror}) ; "
                                       "dans un run graal, seuls /workspace et /tmp sont inscriptibles", line)
                    self.log.note(f"Le répertoire {p} de la bibliothèque {ref} a été créé.")
                lib = FsLibrary(ref, p, None, readonly, self.log)
        elif eng == "S3":
            if not path or not path.startswith("s3://"):
                raise SasError(f"LIBNAME {ref} S3 : chemin s3://bucket/préfixe attendu", line)
            lib = FsLibrary(ref, path[5:], s3_filesystem(opts, self), readonly, self.log)
            lib.engine = "S3"
        elif eng == "ICEBERG":
            lib = IcebergLibrary(ref, opts.get("NAMESPACE") or path)
        elif eng in ("POSTGRES", "POSTGRESQL", "PGSQL", "JDBC"):
            if eng == "JDBC" and not opts.get("URL"):
                raise SasError(f"LIBNAME {ref} JDBC : URL= attendue", line)
            lib = PostgresLibrary(ref, opts, self)
        else:
            raise Unsupported(f"Le moteur LIBNAME {eng}", line)
        self.libs[ref] = lib
        self.log.note(f"La bibliothèque {ref} est affectée (moteur {lib.engine}).")

    def _filename(self, lx, line):
        ref = lx.expect_name("Référence de fichier").upper()
        t = lx.peek()
        if t.is_name("CLEAR"):
            self.filerefs.pop(ref, None)
            return
        if t.is_name("TEMP"):
            import tempfile
            fd, p = tempfile.mkstemp(prefix="graal-sas-", suffix=".tmp")
            os.close(fd)
            self.filerefs[ref] = p
            return
        if t.kind == "NAME":
            dev = t.upper
            raise Unsupported(f"FILENAME … {dev}", line)
        if t.kind != "STR":
            raise SasError("FILENAME : chemin attendu", line)
        path = lx.next().value
        while not lx.at_end():
            k = lx.next()
            if k.kind == "NAME" and k.upper in ("ENCODING", "LRECL", "RECFM", "TERMSTR"):
                if lx.accept_op("="):
                    lx.next()
                continue
            raise Unsupported(f"FILENAME … {k.value}", line)
        if not os.path.isabs(path):
            found = [c for c in self._candidates(path) if os.path.exists(c)]
            path = found[0] if found else os.path.join(self.out_dir, path)
        self.filerefs[ref] = path

    # --- fin ----------------------------------------------------------------------------------------
    def finish(self, start):
        try:
            self.ods.close_all()  # un document ODS resté ouvert est écrit, comme à la fin d'une session SAS
        except SasError as e:
            self._fail(e)
        if self.out_dir:
            try:
                os.makedirs(self.out_dir, exist_ok=True)
                with open(os.path.join(self.out_dir, "listing.txt"), "w", encoding="utf-8") as f:
                    f.write("\n".join(self.listing))
            except OSError:
                pass
        if self.dump_work:
            self.dump_work_tables(self.dump_work)
        status = {
            "engine": f"graal-sas {__version__}",
            "exit_code": self.exit_code,
            "errors": self.log.errors,
            "warnings": self.log.warnings,
            "notes": self.log.notes,
            "steps": len(self.steps),
            "seconds": round(time.time() - start, 3),
            "work_tables": {m: self.work.tables[m].nobs for m in self.work.members()},
        }
        if self.ods.outputs:
            # Un fichier écrit plusieurs fois (une feuille de plus par PROC EXPORT, destination ODS rouverte)
            # n'est listé qu'une fois, à sa première place, avec son dernier état.
            final = {}
            for o in self.ods.outputs:
                final[o["path"]] = o
            status["outputs"] = [dict(o, name=os.path.relpath(o["path"], self.out_dir)
                                      if self.out_dir and o["path"].startswith(self.out_dir) else o["path"])
                                 for o in final.values()]
        if self.out_dir:
            try:
                with open(os.path.join(self.out_dir, "status.json"), "w", encoding="utf-8") as f:
                    json.dump(dict(status, step_detail=self.steps), f, ensure_ascii=False, indent=1)
            except OSError:
                pass
        verdict = {EXIT_OK: "terminé", EXIT_ERROR: "ERROR", EXIT_UNSUPPORTED: "construction non prise en charge",
                   EXIT_CRASH: "panne du moteur"}[self.exit_code]
        self.log.raw(f"NOTE: graal-sas : {verdict} — {self.log.errors} ERROR, {self.log.warnings} WARNING, "
                     f"{len(self.steps)} étape(s), {status['seconds']} s.")
        self.status = status
        return self.exit_code

    def dump_work_tables(self, directory):
        """Écrit chaque table WORK en CSV (banc de conformité) : noms de colonnes, puis valeurs brutes."""
        import csv
        os.makedirs(directory, exist_ok=True)
        for m in self.work.members():
            t = self.work.tables[m]
            with open(os.path.join(directory, f"{m.lower()}.csv"), "w", encoding="utf-8", newline="") as f:
                w = csv.writer(f, lineterminator="\n")
                w.writerow([c.name for c in t.columns])
                for r in t.df.itertuples(index=False, name=None):
                    w.writerow([("" if (isinstance(v, float) and v != v) else
                                 (repr(v) if isinstance(v, float) and not v.is_integer() else
                                  (str(int(v)) if isinstance(v, float) else v))) for v in r])
            meta = {"columns": [{"name": c.name, "type": c.type, "length": c.length, "format": c.format,
                                 "label": c.label} for c in t.columns]}
            with open(os.path.join(directory, f"{m.lower()}.meta.json"), "w", encoding="utf-8") as f:
                json.dump(meta, f, ensure_ascii=False)
