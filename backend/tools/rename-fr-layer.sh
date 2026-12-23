#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# rename-fr-layer.sh — workstream C5: the Java packages fr.layer4.* become graal.systems.*.
#
# Replayable: knows NO file by its name. It rereads the tree (git ls-files) and applies
# backend/tools/rename-fr-layer.tsv, the per-module table (see its header). On a more recent main,
# just rerun it; a second pass changes nothing.
#
#   backend/tools/rename-fr-layer.sh            moves (git mv, in the index) then rewrites (in
#                                               the working tree only)
#   backend/tools/rename-fr-layer.sh --dry-run  computes everything, checks everything, writes nothing
#
# Two commits, in this order, so that git log --follow finds each file:
#   git commit       the pure renames (100 % similarity) that the index carries;
#   git commit -a    the rewrites that the working tree carries.
#
# What it does, in order:
#   1. git mv of each .java stored under src/*/java/fr/layer4/ (outside "exclu") to the folder of
#      its new package;
#   2. in the files of backend/ (.java .ftl .yml .yaml .properties .xml .md .toml) and the
#      "fichier" and "historique" ones of the table, outside "intact":
#      - removes the YAML log lines of the table ("log"), or changes their key if the table
#        gives a destination key;
#      - in a moved file, converts @ComponentScan("<its own package>") into
#        @ComponentScan(basePackageClasses = <Class>.class): same scope, but the compiler
#        sees it. A scan targeting ANOTHER package stays a literal (renamed): its overflows
#        are fixed in another PR;
#      - replaces the table's prefixes, anchored on a whole segment, in dotted form
#        (packages, imports, FQCN, literals) and in "/" form (source paths); in a
#        .ftl, only inside quoted strings; in a "historique"
#        (.gitleaks.toml), by ADDING the new name to the old one, "(?:old|new)", because
#        today's configuration also rereads the commits from before the rename.
# It refuses to touch anything (code 1) if:
#   - the tree is not clean;
#   - the table is malformed, or a rule is masked by a more general rule placed before it;
#   - an fr.layer4 file outside the allowlist has no rule, or its package and path diverge;
#   - two classes would end up under the same FQCN (collision), or a target file already exists;
#   - a rewritten FQCN reference does not designate the new location of the class it named.
#
# Out of its scope, deliberately: the Maven groupIds (workstream C8), backend/clients/ and the
# */remote-* modules (deleted by C6), user data (bootstrap CSVs, main_class_name
# of tests, loggers of external images: none matches the table's prefixes).
set -euo pipefail

top=$(git rev-parse --show-toplevel)
cd "$top"
table=backend/tools/rename-fr-layer.tsv
mode=${1:-}
case "$mode" in
  ''|--dry-run) ;;
  *) echo "usage : $0 [--dry-run]" >&2; exit 2 ;;
esac
[ -f "$table" ] || { echo "rename-fr-layer: table not found: $table" >&2; exit 1; }
if [ "$mode" != --dry-run ] && [ -n "$(git status --porcelain)" ]; then
  echo "rename-fr-layer: the working tree is not clean; commit or stash first." >&2
  exit 1
fi

exec python3 - "$table" "$mode" <<'PY'
import collections, fnmatch, os, re, subprocess, sys

TABLE, MODE = sys.argv[1], sys.argv[2]
DRY = MODE == '--dry-run'
EXTS = ('.java', '.ftl', '.yml', '.yaml', '.properties', '.xml', '.md', '.toml')
errors = []


def die(msg):
    print(f'rename-fr-layer : {msg}', file=sys.stderr)
    sys.exit(1)


def git(*args):
    return subprocess.run(['git', *args], check=True, capture_output=True, text=True).stdout


def glob_of(scope):
    return scope + '*' if scope.endswith('/') else scope


def in_scope(path, scope):
    return scope == '*' or fnmatch.fnmatchcase(path, glob_of(scope))


# ---------------------------------------------------------------- table
Rule = collections.namedtuple('Rule', 'line kind scope src dst why')
prules, exclus, intacts, files, historiques, logs = [], [], [], [], [], []
PKG = re.compile(r'fr\.layer4(\.[A-Za-z_]\w*)+')
NEW = re.compile(r'graal\.systems(\.[A-Za-z_]\w*)+')
with open(TABLE, encoding='utf-8') as fh:
    for n, raw in enumerate(fh, 1):
        line = raw.rstrip('\n')
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        cols = line.split('\t')
        if len(cols) != 5:
            die(f'{TABLE}:{n}: expected 5 tab-separated columns, read {len(cols)}')
        r = Rule(n, *cols)
        if r.kind == 'paquet':
            if not PKG.fullmatch(r.src) or not (r.dst == '=' or NEW.fullmatch(r.dst)):
                die(f'{TABLE}:{n}: "{r.src} -> {r.dst}" is not fr.layer4.x -> graal.systems.y')
            prules.append(r)
        elif r.kind == 'exclu':
            exclus.append(r)
        elif r.kind == 'intact':
            intacts.append(r)
        elif r.kind == 'fichier':
            files.append(r)
        elif r.kind == 'historique':
            # The alternative "(?:a|b)" is a regular expression syntax, and the added
            # comment starts with "#": both only make sense in the gitleaks configuration.
            if not r.scope.endswith('.toml'):
                die(f'{TABLE}:{n}: "historique" only applies to a .toml, not "{r.scope}"')
            historiques.append(r)
        elif r.kind == 'log':
            if not re.fullmatch(r'fr\.layer4(\.\w+)*', r.src):
                die(f'{TABLE}:{n}: unexpected log key "{r.src}"')
            if r.dst != '-' and not re.fullmatch(r'(fr\.layer4|graal\.systems)(\.\w+)*', r.dst):
                die(f'{TABLE}:{n}: unexpected destination log key "{r.dst}"')
            logs.append(r)
        else:
            die(f'{TABLE}:{n} : unknown type "{r.kind}"')

# A more general rule placed BEFORE a more specific one, on a scope that encompasses it, masks it.
for j, rj in enumerate(prules):
    for ri in prules[:j]:
        covers = ri.scope == '*' or (rj.scope != '*' and rj.scope.startswith(ri.scope))
        if covers and (rj.src == ri.src or rj.src.startswith(ri.src + '.')):
            die(f'{TABLE}:{rj.line}: "{rj.src}" is masked by line {ri.line} "{ri.src}"')

excluded = lambda p: any(in_scope(p, r.scope) for r in exclus)
untouched = lambda p: any(in_scope(p, r.scope) for r in intacts)
historical = lambda p: any(in_scope(p, r.scope) for r in historiques)

_sets = {}


def ruleset(path):
    """Rules applicable to a file (ORIGINAL path), in the table's order."""
    key = tuple(i for i, r in enumerate(prules) if in_scope(path, r.scope))
    if key not in _sets:
        first = {}
        for i in key:
            first.setdefault(prules[i].src, prules[i])  # the first one wins; the following ones are inert
        rs = list(first.values())
        alt = lambda f: '|'.join(re.escape(f(r.src)) for r in rs)
        _sets[key] = (
            re.compile(r'(?<![\w.$])(' + alt(lambda s: s) + r')(?![\w$])'),
            re.compile(r'(?<![\w$])(' + alt(lambda s: s.replace('.', '/')) + r')(?![\w$])'),
            {r.src: (r.src if r.dst == '=' else r.dst) for r in rs},
        )
    return _sets[key]


def rewrite(text, path, check=None):
    dotted, slashed, to = ruleset(path)

    def dsub(m):
        new = to[m.group(1)]
        if check:
            check(m, new)
        return new

    text = dotted.sub(dsub, text)
    return slashed.sub(lambda m: to[m.group(1).replace('/', '.')].replace('.', '/'), text)


HIST_NOTE = ('# rename-fr-layer.sh (C5): "(?:old|new)". The old name stays for the commits '
             'from before the rename, which `gitleaks git` rereads with this configuration; the new one covers '
             'l\'arbre.')


def rewrite_hist(text, path):
    """"historique": each renamed reference becomes "(?:old|new)", only once."""
    dotted, slashed, to = ruleset(path)

    def alt(m, sep):
        old = m.group(1)
        new = to[old.replace(sep, '.')].replace('.', sep)
        if new == old or m.string.endswith('(?:', 0, m.start()):  # whitelist, or already done
            return old
        return f'(?:{old}|{new})'

    out = []
    for line in text.splitlines(keepends=True):
        new_line = slashed.sub(lambda m: alt(m, '/'), dotted.sub(lambda m: alt(m, '.'), line))
        if new_line != line:
            indent = re.match(r'[ \t]*', line).group(0)
            out.append(f'{indent}{HIST_NOTE}\n')
        out.append(new_line)
    return ''.join(out)


# ---------------------------------------------------------------- inventory of classes
tracked = git('ls-files', '-z').split('\0')
tracked = [p for p in tracked if p]
SRC = re.compile(r'^(.*/src/[^/]+/java)/(.+)\.java$')
# A fully commented-out file ("//package … ;") is moved too: it keeps its history.
PACKAGE = re.compile(r'^\s*(?://\s*)?package\s+([\w.]+)\s*;', re.M)


def read(path):
    with open(path, 'rb') as fh:
        return fh.read().decode('utf-8', 'surrogateescape')


def write(path, text):
    with open(path, 'wb') as fh:
        fh.write(text.encode('utf-8', 'surrogateescape'))


moves = {}                              # original path -> new path
new_fqcn = {}                           # original path -> FQCN after
fqcn_map = collections.defaultdict(set)  # FQCN before -> possible FQCNs after
all_after = collections.defaultdict(list)
main_before = {}                         # FQCN (src/main) before -> path
for p in tracked:
    m = SRC.match(p)
    if not m:
        continue
    root, rel = m.groups()
    old = rel.replace('/', '.')
    new = old
    if rel.startswith('fr/layer4/'):
        declared = PACKAGE.search(read(p))
        if not declared or declared.group(1) != old.rsplit('.', 1)[0]:
            errors.append(f'{p}: the declared package ({declared and declared.group(1)}) does not follow its path')
            continue
        if not excluded(p):
            new = rewrite(old, p)
            if new == old or not new.startswith('graal.systems.'):
                errors.append(f'{p}: no rule of the table renames {old}')
                continue
            moves[p] = f'{root}/{new.replace(".", "/")}.java'
    new_fqcn[p] = new
    fqcn_map[old].add(new)
    all_after[new].append(p)
    if '/src/main/java' in root:
        main_before[old] = p

for fq, paths in sorted(all_after.items()):
    if len(paths) > 1 and any(q in moves for q in paths):
        errors.append(f'collision: {fq} would be carried by ' + ', '.join(paths))
existing = set(tracked) - set(moves)
for src, dst in sorted(moves.items()):
    if dst in existing:
        errors.append(f'collision: {src} -> {dst}, which already exists')

# ---------------------------------------------------------------- rewrite (in memory)
AFTER_FQCN = re.compile(r'((?:\.[a-z_]\w*)*)\.([A-Z]\w*)')
SCAN = re.compile(r'@ComponentScan\(\s*(?:(?:value|basePackages)\s*=\s*)?"([\w.]+)"\s*\)')
QUOTED = re.compile(r'"[^"\n]*"')
content = []
for p in tracked:
    if untouched(p):
        continue
    if ((p.startswith('backend/') and p.endswith(EXTS)) or historical(p)
            or any(in_scope(p, r.scope) for r in files)):
        content.append(p)

rewritten, converted, kept_literal, dropped_logs, hist_lines = {}, [], [], [], []
for p in content:
    before = read(p)
    text = before
    lineno = lambda pos: text.count('\n', 0, pos) + 1

    if p.endswith(('.yml', '.yaml')) and not excluded(p):
        for r in logs:
            if in_scope(p, r.scope):
                # (?:\r?\n|\Z): the last line of a file does not always have an end of line.
                pat = re.compile(r'^([ \t]+)' + re.escape(r.src) + r'([ \t]*:[ \t]*[A-Za-z]+[ \t]*(?:\r?\n|\Z))', re.M)
                for m in pat.finditer(text):
                    what = 'supprimee' if r.dst == '-' else f'-> {r.dst}'
                    dropped_logs.append(f'{p}:{lineno(m.start())} {m.group(0).strip()} {what}')
                text = pat.sub('' if r.dst == '-' else (lambda m, d=r.dst: m.group(1) + d + m.group(2)), text)

    if p in moves:
        own_pkg = new_fqcn[p].rsplit('.', 1)[0]
        cls = new_fqcn[p].rsplit('.', 1)[1]

        def scan(m):
            lit = m.group(1)
            if rewrite(lit, p) == own_pkg:
                converted.append(f'{moves[p]}:{lineno(m.start())} "{lit}" -> {cls}.class')
                return f'@ComponentScan(basePackageClasses = {cls}.class)'
            if lit.startswith('fr.layer4.'):
                kept_literal.append(f'{moves[p]}:{lineno(m.start())} "{lit}" -> "{rewrite(lit, p)}"')
            return m.group(0)

        text = SCAN.sub(scan, text)

    def check(m, new, p=p, src_text=None):
        tail = AFTER_FQCN.match(m.string, m.end())
        olds = [(m.group(1), new)]
        if tail:
            olds.append((m.group(1) + tail.group(0), new + tail.group(0)))
        for old, got in olds:
            if old in fqcn_map and got not in fqcn_map[old]:
                errors.append(f'{p}:{m.string.count(chr(10), 0, m.start()) + 1}: {old} rewritten as {got}, '
                              f'whereas the class goes to {" or ".join(sorted(fqcn_map[old]))}')

    if historical(p):
        text = rewrite_hist(text, p)
        hist_lines += [f'{p}:{i} {line.strip()}' for i, line in enumerate(text.splitlines(), 1)
                       if '(?:' in line and not line.lstrip().startswith('#')
                       and line not in before.splitlines()]
    elif p.endswith('.ftl'):
        text = QUOTED.sub(lambda m: rewrite(m.group(0), p, check), text)
    else:
        text = rewrite(text, p, check)

    if p in moves:
        declared = PACKAGE.search(text)
        want = new_fqcn[p].rsplit('.', 1)[0]
        if not declared or declared.group(1) != want:
            errors.append(f'{p}: after rewriting, the declared package is not {want}')
    if text != before:
        rewritten[p] = text

# Scope of each scan (literal @ComponentScan, package of a @SpringBootApplication): the
# src/main classes it covers before and after. A difference does not stop the script; it is reported.
def covered(base, universe):
    return {fq for fq in universe if fq == base or fq.startswith(base + '.')}


main_after = {}
for fq, p in main_before.items():
    for x in fqcn_map[fq]:
        main_after[x] = p
BOOT = re.compile(r'@SpringBootApplication\b(\(\s*(?:[^()]|\([^()]*\))*\))?')
perimeter = []
for p in content:
    if not p.endswith('.java'):
        continue
    src_text = read(p)
    declared = PACKAGE.search(src_text)
    bases = [(f'@ComponentScan("{m.group(1)}")', m.group(1)) for m in SCAN.finditer(src_text)]
    for m in BOOT.finditer(src_text):
        lit = re.search(r'scanBasePackages\s*=\s*"([\w.]+)"', m.group(1) or '')
        base = lit.group(1) if lit else (declared.group(1) if declared else '')
        bases.append((f'@SpringBootApplication (package {base})', base))
    for label, base in bases:
        if not base:
            continue
        after_base = rewrite(base, p)
        want = {x for fq in covered(base, main_before) for x in fqcn_map[fq]}
        got = covered(after_base, main_after)
        lost, gained = sorted(want - got), sorted(got - want)
        if lost or gained:
            mod = lambda fq: main_after.get(fq, '?').split('/src/')[0]
            perimeter.append(f'{p} {label} -> {after_base} :'
                             + ''.join(f'\n      perd  {fq}  ({mod(fq)})' for fq in lost)
                             + ''.join(f'\n      gagne {fq}  ({mod(fq)})' for fq in gained))

if errors:
    print('rename-fr-layer: STOP, nothing was modified.', file=sys.stderr)
    for e in errors:
        print('  ' + e, file=sys.stderr)
    sys.exit(1)

# ---------------------------------------------------------------- rapport
print(f'rename-fr-layer : {len(moves)} files to move, {len(rewritten)} files to rewrite')
print(f'  @ComponentScan converted to basePackageClasses: {len(converted)}')
for c in converted:
    print('    ' + c)
print(f'  @ComponentScan left as literals (targeting a package other than their own): {len(kept_literal)}')
for c in kept_literal:
    print('    ' + c)
print(f'  log lines removed or converted: {len(dropped_logs)}')
for c in dropped_logs:
    print('    ' + c)
print(f'  references kept AND added ("history"): {len(hist_lines)}')
for c in hist_lines:
    print('    ' + c)
print(f'  scans whose scope (src/main classes) changes: {len(perimeter)}')
for c in perimeter:
    print('    ' + c)
dups = sorted((fq, ps) for fq, ps in all_after.items() if len(ps) > 1)
print(f'  FQCNs already duplicated before the script, outside moved files: {len(dups)}')
for fq, ps in dups:
    print(f'    {fq} : ' + ', '.join(ps))

if DRY:
    print('rename-fr-layer: --dry-run, nothing was written.')
    sys.exit(0)

# ---------------------------------------------------------------- execution
by_dir = collections.defaultdict(list)
for src, dst in sorted(moves.items()):
    by_dir[os.path.dirname(dst)].append(src)
for d, srcs in sorted(by_dir.items()):
    os.makedirs(d, exist_ok=True)
    for i in range(0, len(srcs), 200):
        subprocess.run(['git', 'mv', '--', *srcs[i:i + 200], d + '/'], check=True)
for src in moves:
    d = os.path.dirname(src)
    while d and os.path.isdir(d) and not os.listdir(d):
        os.rmdir(d)
        d = os.path.dirname(d)
# The rewrites go into the working tree ONLY: the index carries only pure renames.
# A single "move + rewrite" commit would drop below 50 % similarity the small files
# full of FQCNs (ActivityRepositoryAdapter: 40 %, measured) and git log --follow would lose them.
for p, text in rewritten.items():
    write(moves.get(p, p), text)
print('rename-fr-layer: done.')
print('  index         : the git mv, pure renames (100 %)        -> git commit          (1/2)')
print('  working tree  : the rewrites                            -> git commit -a       (2/2)')
PY
