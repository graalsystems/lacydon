# SPDX-License-Identifier: Apache-2.0
"""Point d'entrée : ``graal-sas run programme.sas [--out DIR] [--files DIR] [--dump-work DIR]``.

Le code de sortie est celui du programme (0 / 1 / 2 / 3, voir errors.py) : le conteneur le propage tel
quel (``exec graal-sas run …`` dans sas.run.sh), et le Job Kubernetes passe Complete ou Failed sur lui.
La dernière ligne du journal est ``GRAAL_RUN_RESULTS {…}`` : le résumé que graal range dans le run.

Un PROJET (plusieurs programmes, macros d'autocall, référentiels, données) arrive de deux façons, et le
programme principal se désigne alors par son chemin dans le projet :

- ``--project-zip archive.zip`` : l'archive est extraite dans ``--project-dir`` (chemins relatifs seulement,
  ni ``..`` ni lien symbolique, taille bornée) ;
- ``--project-git https://…`` (``--git-revision``, ``--git-subdir``, ``--git-user``, mot de passe dans
  ``GRAAL_GIT_PASSWORD``) : le dépôt est cloné par dulwich, sans binaire git.

Le répertoire de travail devient la racine du projet : un chemin relatif (``%INCLUDE``, ``LIBNAME``,
``SASAUTOS``, ``PROC IMPORT``) s'y résout. ``--publish s3://bucket/préfixe`` copie à la fin, succès ou
échec, les fichiers de ``--out`` (listing, rapports ODS, exports) sous ce préfixe : graal les montre avec
le run."""

import argparse
import json
import os
import re
import stat
import sys
import zipfile

from . import __version__
from .session import Session

MAX_PROJECT_BYTES = 2 * 1024 ** 3
MAX_PROJECT_FILES = 100_000
SHA = re.compile(r"^[0-9a-f]{40}$")


class ProjectError(Exception):
    pass


def unzip_project(archive, dest):
    """Extraction protégée : chaque membre reste sous ``dest`` (pas de chemin absolu, pas de ``..``, pas de
    lien symbolique), et l'archive est bornée en taille et en nombre de fichiers."""
    try:
        zf = zipfile.ZipFile(archive)
    except (OSError, zipfile.BadZipFile) as e:
        raise ProjectError(f"l'archive du projet {archive} n'est pas un zip lisible ({e})")
    infos = zf.infolist()
    if len(infos) > MAX_PROJECT_FILES:
        raise ProjectError(f"l'archive du projet compte {len(infos)} membres (au plus {MAX_PROJECT_FILES})")
    if sum(i.file_size for i in infos) > MAX_PROJECT_BYTES:
        raise ProjectError("l'archive du projet dépasse 2 Gio une fois extraite")
    root = os.path.realpath(dest)
    os.makedirs(root, exist_ok=True)
    for i in infos:
        name = i.filename.replace("\\", "/")
        if name.startswith("/") or re.match(r"^[A-Za-z]:", name) or ".." in name.split("/"):
            raise ProjectError(f"membre refusé dans l'archive du projet : {i.filename}")
        if stat.S_ISLNK(i.external_attr >> 16):
            raise ProjectError(f"lien symbolique refusé dans l'archive du projet : {i.filename}")
        target = os.path.realpath(os.path.join(root, name))
        if target != root and not target.startswith(root + os.sep):
            raise ProjectError(f"membre refusé dans l'archive du projet : {i.filename}")
        if name.endswith("/"):
            os.makedirs(target, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with zf.open(i) as src, open(target, "wb") as out:
            while True:
                chunk = src.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
    # une archive faite d'un seul dossier (projet/…) : sa racine est ce dossier, comme un dépôt cloné
    entries = [e for e in os.listdir(root) if not e.startswith("__MACOSX")]
    if len(entries) == 1 and os.path.isdir(os.path.join(root, entries[0])):
        return os.path.join(root, entries[0])
    return root


def clone_project(url, dest, revision=None, user=None):
    if not url.startswith("https://"):
        raise ProjectError("le dépôt du projet doit être une URL https:// (ni ssh, ni file, ni git://)")
    from dulwich import porcelain
    kw = {}
    password = os.environ.get("GRAAL_GIT_PASSWORD")
    if user:
        kw["username"] = user
    if password:
        kw["password"] = password
    err = open(os.devnull, "wb")
    try:
        if revision and SHA.match(revision):
            repo = porcelain.clone(url, dest, errstream=err, **kw)
            porcelain.reset(repo, "hard", revision.encode())
        else:
            repo = porcelain.clone(url, dest, depth=1, branch=revision.encode() if revision else None,
                                   errstream=err, **kw)
        head = repo.head().decode()
    except Exception as e:  # dulwich lève des erreurs variées (HTTP, ref absente, authentification)
        msg = str(e).replace(password, "***") if password else str(e)
        raise ProjectError(f"clonage du dépôt {url} impossible : {e.__class__.__name__} {msg}"[:400])
    finally:
        err.close()
    return head


def publish(out_dir, uri, log):
    """Copie les fichiers de ``out_dir`` sous ``uri`` (s3://bucket/préfixe), identifiants de l'environnement
    (AWS_*, posés par graal depuis le Secret du run). Rend {chemin relatif: uri}."""
    if not re.match(r"^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/.*)?$", uri):
        raise ProjectError(f"--publish attend s3://bucket/préfixe, reçu {uri}")
    from .libraries import s3_filesystem
    fs = s3_filesystem({}, None)
    base = uri.rstrip("/")
    done = {}
    for d, _, files in os.walk(out_dir):
        for f in sorted(files):
            p = os.path.join(d, f)
            rel = os.path.relpath(p, out_dir).replace(os.sep, "/")
            target = f"{base}/{rel}"
            fs.put_file(p, target[5:])
            done[rel] = target
            log(f"NOTE: Publié : {rel} → {target}")
    return done


def main(argv=None):
    p = argparse.ArgumentParser(prog="graal-sas")
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="exécuter un programme SAS")
    r.add_argument("program", help="programme principal (chemin dans le projet, ou absolu)")
    r.add_argument("--out", default=None, help="répertoire des sorties (listing.txt, status.json, fichiers)")
    r.add_argument("--files", default=None, help="répertoire des fichiers du job (INFILE, %INCLUDE)")
    r.add_argument("--secrets", default=None, help="fichier des secrets du job (unseal.properties)")
    r.add_argument("--dump-work", default=None, help="écrire les tables WORK en CSV (banc de conformité)")
    r.add_argument("--autoexec", default=None, help="programme exécuté avant (LIBNAME, OPTIONS…)")
    r.add_argument("--project-zip", default=None, help="archive zip du projet, extraite avant le run")
    r.add_argument("--project-git", default=None, help="dépôt git https du projet, cloné avant le run")
    r.add_argument("--git-revision", default=None, help="branche, étiquette ou commit (40 hex)")
    r.add_argument("--git-subdir", default=None, help="sous-dossier du dépôt qui est la racine du projet")
    r.add_argument("--git-user", default=None, help="utilisateur git (mot de passe : GRAAL_GIT_PASSWORD)")
    r.add_argument("--project-dir", default=None, help="où extraire ou cloner le projet")
    r.add_argument("--publish", default=None, help="s3://bucket/préfixe où copier les sorties à la fin")
    r.add_argument("--no-listing-echo", action="store_true", help="ne pas recopier le listing dans le journal")
    r.add_argument("--no-results-line", action="store_true", help="ne pas écrire la ligne GRAAL_RUN_RESULTS")
    sub.add_parser("version")
    a = p.parse_args(argv)
    if a.cmd == "version":
        print(f"graal-sas {__version__}")
        return 0

    def fail(msg, code=2):
        print(f"ERROR: {msg}")
        if not a.no_results_line:
            print("GRAAL_RUN_RESULTS " + json.dumps({"engine": f"graal-sas {__version__}", "exit_code": code,
                                                     "errors": 1, "warnings": 0, "steps": 0, "seconds": 0},
                                                    ensure_ascii=False))
        sys.stdout.flush()
        return code

    project = None
    try:
        if a.project_zip and a.project_git:
            return fail("--project-zip et --project-git s'excluent")
        if a.project_zip or a.project_git:
            dest = a.project_dir or os.path.join(os.getcwd(), "project")
            if a.project_zip:
                project = unzip_project(a.project_zip, dest)
                print(f"NOTE: Projet extrait de {os.path.basename(a.project_zip)} dans {project}")
            else:
                head = clone_project(a.project_git, dest, a.git_revision, a.git_user)
                project = dest
                print(f"NOTE: Projet cloné de {a.project_git} ({a.git_revision or 'branche par défaut'}, "
                      f"commit {head})")
            if a.git_subdir:
                sub_dir = os.path.realpath(os.path.join(project, a.git_subdir))
                if not sub_dir.startswith(os.path.realpath(project)) or not os.path.isdir(sub_dir):
                    return fail(f"le sous-dossier {a.git_subdir} n'existe pas dans le projet")
                project = sub_dir
            os.chdir(project)
    except ProjectError as e:
        return fail(str(e))

    program = a.program
    if not os.path.isabs(program) and project and not os.path.exists(program):
        return fail(f"le programme principal {program} n'existe pas dans le projet")
    try:
        with open(program, encoding="utf-8", errors="replace") as f:
            text = f.read()
    except OSError as e:
        return fail(f"impossible de lire le programme {program} ({e.strerror})")
    s = Session(program_path=os.path.abspath(program), out_dir=a.out, files_dir=a.files, secrets_path=a.secrets,
                echo_listing=not a.no_listing_echo, dump_work=a.dump_work)
    if a.autoexec:
        with open(a.autoexec, encoding="utf-8") as f:
            text = f.read() + "\n" + text
    code = s.run_text(text)
    outputs = list(s.status.get("outputs") or [])
    if a.publish and a.out:
        try:
            published = publish(a.out, a.publish, print)
        except Exception as e:  # ProjectError, erreurs S3 (droits, réseau) : le run ne peut pas se dire réussi
            print(f"ERROR: publication des sorties vers {a.publish} impossible : {e.__class__.__name__} {e}"[:400])
            code = max(code, 2)
            published = {}
        for o in outputs:
            uri = published.get(o.get("name", ""))
            if uri:
                o["uri"] = uri
        known = {o.get("name") for o in outputs}
        for rel, uri in published.items():
            if rel not in known and rel != "status.json":
                outputs.append({"kind": "LISTING" if rel == "listing.txt" else "FILE", "name": rel, "uri": uri})
    if not a.no_results_line:
        res = {k: v for k, v in s.status.items() if k in ("engine", "exit_code", "errors", "warnings", "steps",
                                                         "seconds", "work_tables")}
        res["exit_code"] = code
        if outputs:
            res["outputs"] = [{k: v for k, v in o.items() if k != "path"} for o in outputs[:200]]
        line = json.dumps(res, ensure_ascii=False)
        if len(line) > 60000:
            res.pop("work_tables", None)
            line = json.dumps(res, ensure_ascii=False)
        print("GRAAL_RUN_RESULTS " + line)
    sys.stdout.flush()
    return code


if __name__ == "__main__":
    sys.exit(main())
