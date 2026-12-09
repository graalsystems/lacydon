#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# rename-fr-layer.sh — chantier C5 : les paquets Java fr.layer4.* deviennent graal.systems.*.
#
# Rejouable : ne connait AUCUN fichier par son nom. Il relit l'arbre (git ls-files) et applique
# backend/tools/rename-fr-layer.tsv, la table par module (voir son en-tete). Sur un main plus recent,
# il suffit de le relancer ; une deuxieme passe ne change rien.
#
#   backend/tools/rename-fr-layer.sh            deplace (git mv, dans l'index) puis reecrit (dans
#                                               l'arbre de travail seulement)
#   backend/tools/rename-fr-layer.sh --dry-run  calcule tout, verifie tout, n'ecrit rien
#
# Deux commits, dans cet ordre, pour que git log --follow retrouve chaque fichier :
#   git commit       les renommages purs (100 % de similarite) que l'index porte ;
#   git commit -a    les reecritures que l'arbre de travail porte.
#
# Ce qu'il fait, dans l'ordre :
#   1. git mv de chaque .java rangé sous src/*/java/fr/layer4/ (hors « exclu ») vers le dossier de
#      son nouveau paquet ;
#   2. dans les fichiers de backend/ (.java .ftl .yml .yaml .properties .xml .md .toml) et les
#      « fichier » et « historique » de la table, hors « intact » :
#      - supprime les lignes de log YAML de la table (« log »), ou en change la cle si la table
#        donne une cle d'arrivee ;
#      - dans un fichier deplace, convertit @ComponentScan("<son propre paquet>") en
#        @ComponentScan(basePackageClasses = <Classe>.class) : meme perimetre, mais le compilateur
#        le voit. Un balayage qui vise un AUTRE paquet reste un litteral (renomme) : ses debordements
#        se corrigent dans une autre PR ;
#      - remplace les prefixes de la table, ancres sur un segment entier, sous la forme pointee
#        (paquets, imports, FQCN, litteraux) et sous la forme en « / » (chemins de sources) ; dans un
#        .ftl, uniquement a l'interieur des chaines entre guillemets ; dans un « historique »
#        (.gitleaks.toml), en AJOUTANT le nouveau nom a l'ancien, « (?:ancien|nouveau) », parce que
#        la configuration du jour relit aussi les commits d'avant le renommage.
# Il refuse de toucher a quoi que ce soit (code 1) si :
#   - l'arbre n'est pas propre ;
#   - la table est mal formee, ou une regle est masquee par une regle plus generale placee avant ;
#   - un fichier fr.layer4 hors liste blanche n'a pas de regle, ou son paquet et son chemin divergent ;
#   - deux classes finiraient sous le meme FQCN (collision), ou un fichier cible existe deja ;
#   - une reference FQCN reecrite ne designe pas la nouvelle place de la classe qu'elle nommait.
#
# Hors de sa portee, volontairement : les groupIds Maven (chantier C8), backend/clients/ et les
# modules */remote-* (supprimes par C6), les donnees utilisateur (CSV d'amorcage, main_class_name
# de tests, loggers d'images externes : aucune ne correspond aux prefixes de la table).
set -euo pipefail

top=$(git rev-parse --show-toplevel)
cd "$top"
table=backend/tools/rename-fr-layer.tsv
mode=${1:-}
case "$mode" in
  ''|--dry-run) ;;
  *) echo "usage : $0 [--dry-run]" >&2; exit 2 ;;
esac
[ -f "$table" ] || { echo "rename-fr-layer : table introuvable : $table" >&2; exit 1; }
if [ "$mode" != --dry-run ] && [ -n "$(git status --porcelain)" ]; then
  echo "rename-fr-layer : l'arbre de travail n'est pas propre ; committer ou remiser d'abord." >&2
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
prules, exclus, intacts, fichiers, historiques, logs = [], [], [], [], [], []
PKG = re.compile(r'fr\.layer4(\.[A-Za-z_]\w*)+')
NEW = re.compile(r'graal\.systems(\.[A-Za-z_]\w*)+')
with open(TABLE, encoding='utf-8') as fh:
    for n, raw in enumerate(fh, 1):
        line = raw.rstrip('\n')
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        cols = line.split('\t')
        if len(cols) != 5:
            die(f'{TABLE}:{n} : 5 colonnes separees par des tabulations attendues, {len(cols)} lues')
        r = Rule(n, *cols)
        if r.kind == 'paquet':
            if not PKG.fullmatch(r.src) or not (r.dst == '=' or NEW.fullmatch(r.dst)):
                die(f'{TABLE}:{n} : « {r.src} -> {r.dst} » n\'est pas fr.layer4.x -> graal.systems.y')
            prules.append(r)
        elif r.kind == 'exclu':
            exclus.append(r)
        elif r.kind == 'intact':
            intacts.append(r)
        elif r.kind == 'fichier':
            fichiers.append(r)
        elif r.kind == 'historique':
            # L'alternative « (?:a|b) » est une syntaxe d'expression reguliere, et le commentaire
            # ajoute commence par « # » : les deux n'ont de sens que dans la configuration gitleaks.
            if not r.scope.endswith('.toml'):
                die(f'{TABLE}:{n} : « historique » ne vaut que pour un .toml, pas « {r.scope} »')
            historiques.append(r)
        elif r.kind == 'log':
            if not re.fullmatch(r'fr\.layer4(\.\w+)*', r.src):
                die(f'{TABLE}:{n} : cle de log inattendue « {r.src} »')
            if r.dst != '-' and not re.fullmatch(r'(fr\.layer4|graal\.systems)(\.\w+)*', r.dst):
                die(f'{TABLE}:{n} : cle de log d\'arrivee inattendue « {r.dst} »')
            logs.append(r)
        else:
            die(f'{TABLE}:{n} : type inconnu « {r.kind} »')

# Une regle plus generale placee AVANT une plus specifique, sur une portee qui l'englobe, la masque.
for j, rj in enumerate(prules):
    for ri in prules[:j]:
        covers = ri.scope == '*' or (rj.scope != '*' and rj.scope.startswith(ri.scope))
        if covers and (rj.src == ri.src or rj.src.startswith(ri.src + '.')):
            die(f'{TABLE}:{rj.line} : « {rj.src} » est masquee par la ligne {ri.line} « {ri.src} »')

excluded = lambda p: any(in_scope(p, r.scope) for r in exclus)
untouched = lambda p: any(in_scope(p, r.scope) for r in intacts)
historical = lambda p: any(in_scope(p, r.scope) for r in historiques)

_sets = {}


def ruleset(path):
    """Regles applicables a un fichier (chemin d'ORIGINE), dans l'ordre de la table."""
    key = tuple(i for i, r in enumerate(prules) if in_scope(path, r.scope))
    if key not in _sets:
        first = {}
        for i in key:
            first.setdefault(prules[i].src, prules[i])  # la premiere gagne ; les suivantes sont inertes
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


HIST_NOTE = ('# rename-fr-layer.sh (C5) : « (?:ancien|nouveau) ». L\'ancien nom reste pour les commits '
             'd\'avant le renommage, que `gitleaks git` relit avec cette configuration ; le nouveau couvre '
             'l\'arbre.')


def rewrite_hist(text, path):
    """« historique » : chaque reference renommee devient « (?:ancien|nouveau) », une seule fois."""
    dotted, slashed, to = ruleset(path)

    def alt(m, sep):
        old = m.group(1)
        new = to[old.replace(sep, '.')].replace('.', sep)
        if new == old or m.string.endswith('(?:', 0, m.start()):  # liste blanche, ou deja fait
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


# ---------------------------------------------------------------- inventaire des classes
tracked = git('ls-files', '-z').split('\0')
tracked = [p for p in tracked if p]
SRC = re.compile(r'^(.*/src/[^/]+/java)/(.+)\.java$')
# Un fichier entierement commente (« //package … ; ») se deplace aussi : il garde son historique.
PACKAGE = re.compile(r'^\s*(?://\s*)?package\s+([\w.]+)\s*;', re.M)


def read(path):
    with open(path, 'rb') as fh:
        return fh.read().decode('utf-8', 'surrogateescape')


def write(path, text):
    with open(path, 'wb') as fh:
        fh.write(text.encode('utf-8', 'surrogateescape'))


moves = {}                              # chemin d'origine -> nouveau chemin
new_fqcn = {}                           # chemin d'origine -> FQCN apres
fqcn_map = collections.defaultdict(set)  # FQCN avant -> FQCN possibles apres
all_after = collections.defaultdict(list)
main_before = {}                         # FQCN (src/main) avant -> chemin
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
            errors.append(f'{p} : le paquet declare ({declared and declared.group(1)}) ne suit pas son chemin')
            continue
        if not excluded(p):
            new = rewrite(old, p)
            if new == old or not new.startswith('graal.systems.'):
                errors.append(f'{p} : aucune regle de la table ne renomme {old}')
                continue
            moves[p] = f'{root}/{new.replace(".", "/")}.java'
    new_fqcn[p] = new
    fqcn_map[old].add(new)
    all_after[new].append(p)
    if '/src/main/java' in root:
        main_before[old] = p

for fq, paths in sorted(all_after.items()):
    if len(paths) > 1 and any(q in moves for q in paths):
        errors.append(f'collision : {fq} serait porte par ' + ', '.join(paths))
existing = set(tracked) - set(moves)
for src, dst in sorted(moves.items()):
    if dst in existing:
        errors.append(f'collision : {src} -> {dst}, qui existe deja')

# ---------------------------------------------------------------- reecriture (en memoire)
AFTER_FQCN = re.compile(r'((?:\.[a-z_]\w*)*)\.([A-Z]\w*)')
SCAN = re.compile(r'@ComponentScan\(\s*(?:(?:value|basePackages)\s*=\s*)?"([\w.]+)"\s*\)')
QUOTED = re.compile(r'"[^"\n]*"')
content = []
for p in tracked:
    if untouched(p):
        continue
    if ((p.startswith('backend/') and p.endswith(EXTS)) or historical(p)
            or any(in_scope(p, r.scope) for r in fichiers)):
        content.append(p)

rewritten, converted, kept_literal, dropped_logs, hist_lines = {}, [], [], [], []
for p in content:
    before = read(p)
    text = before
    lineno = lambda pos: text.count('\n', 0, pos) + 1

    if p.endswith(('.yml', '.yaml')) and not excluded(p):
        for r in logs:
            if in_scope(p, r.scope):
                # (?:\r?\n|\Z) : la derniere ligne d'un fichier n'a pas toujours de fin de ligne.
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
                errors.append(f'{p}:{m.string.count(chr(10), 0, m.start()) + 1} : {old} reecrit en {got}, '
                              f'or la classe va en {" ou ".join(sorted(fqcn_map[old]))}')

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
            errors.append(f'{p} : apres reecriture, le paquet declare n\'est pas {want}')
    if text != before:
        rewritten[p] = text

# Perimetre de chaque balayage (@ComponentScan litteral, paquet d'un @SpringBootApplication) : les
# classes de src/main qu'il couvre avant et apres. Un ecart n'arrete pas le script ; il est rapporte.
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
        bases.append((f'@SpringBootApplication (paquet {base})', base))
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
    print('rename-fr-layer : ARRET, rien n\'a ete modifie.', file=sys.stderr)
    for e in errors:
        print('  ' + e, file=sys.stderr)
    sys.exit(1)

# ---------------------------------------------------------------- rapport
print(f'rename-fr-layer : {len(moves)} fichiers a deplacer, {len(rewritten)} fichiers a reecrire')
print(f'  @ComponentScan convertis en basePackageClasses : {len(converted)}')
for c in converted:
    print('    ' + c)
print(f'  @ComponentScan laisses en litteral (visent un autre paquet que le leur) : {len(kept_literal)}')
for c in kept_literal:
    print('    ' + c)
print(f'  lignes de log supprimees ou converties : {len(dropped_logs)}')
for c in dropped_logs:
    print('    ' + c)
print(f'  references gardees ET ajoutees (« historique ») : {len(hist_lines)}')
for c in hist_lines:
    print('    ' + c)
print(f'  balayages dont le perimetre (classes de src/main) change : {len(perimeter)}')
for c in perimeter:
    print('    ' + c)
dups = sorted((fq, ps) for fq, ps in all_after.items() if len(ps) > 1)
print(f'  FQCN deja en double avant le script, hors fichiers deplaces : {len(dups)}')
for fq, ps in dups:
    print(f'    {fq} : ' + ', '.join(ps))

if DRY:
    print('rename-fr-layer : --dry-run, rien n\'a ete ecrit.')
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
# Les reecritures vont dans l'arbre de travail SEULEMENT : l'index ne porte que des renommages purs.
# Un meme commit « deplacer + reecrire » ferait tomber sous 50 % de similarite les petits fichiers
# pleins de FQCN (ActivityRepositoryAdapter : 40 %, mesure) et git log --follow les perdrait.
for p, text in rewritten.items():
    write(moves.get(p, p), text)
print('rename-fr-layer : fait.')
print('  index         : les git mv, renommages purs (100 %)  -> git commit          (1/2)')
print('  arbre de trav.: les reecritures                     -> git commit -a       (2/2)')
PY
