# SPDX-License-Identifier: Apache-2.0
"""Entry point: ``graal-sas run program.sas [--out DIR] [--files DIR] [--dump-work DIR]``.

The exit code is that of the program (0 / 1 / 2 / 3, see errors.py): the container propagates it as
is (``exec graal-sas run …`` in sas.run.sh), and the Kubernetes Job goes Complete or Failed based on it.
The last line of the log is ``GRAAL_RUN_RESULTS {…}``: the summary that graal stores in the run.

A PROJECT (several programs, autocall macros, reference data, data) arrives in two ways, and the
main program is then designated by its path within the project:

- ``--project-zip archive.zip``: the archive is extracted into ``--project-dir`` (relative paths only,
  neither ``..`` nor symbolic link, bounded size);
- ``--project-git https://…`` (``--git-revision``, ``--git-subdir``, ``--git-user``, password in
  ``GRAAL_GIT_PASSWORD``): the repository is cloned by dulwich, without a git binary.

The working directory becomes the project root: a relative path (``%INCLUDE``, ``LIBNAME``,
``SASAUTOS``, ``PROC IMPORT``) resolves there. ``--publish s3://bucket/prefix`` copies at the end, success or
failure, the files of ``--out`` (listing, ODS reports, exports) under that prefix: graal shows them with
the run."""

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
    """Protected extraction: each member stays under ``dest`` (no absolute path, no ``..``, no
    symbolic link), and the archive is bounded in size and number of files."""
    try:
        zf = zipfile.ZipFile(archive)
    except (OSError, zipfile.BadZipFile) as e:
        raise ProjectError(f"the project archive {archive} is not a readable zip ({e})")
    infos = zf.infolist()
    if len(infos) > MAX_PROJECT_FILES:
        raise ProjectError(f"the project archive has {len(infos)} members (at most {MAX_PROJECT_FILES})")
    if sum(i.file_size for i in infos) > MAX_PROJECT_BYTES:
        raise ProjectError("the project archive exceeds 2 GiB once extracted")
    root = os.path.realpath(dest)
    os.makedirs(root, exist_ok=True)
    for i in infos:
        name = i.filename.replace("\\", "/")
        if name.startswith("/") or re.match(r"^[A-Za-z]:", name) or ".." in name.split("/"):
            raise ProjectError(f"member refused in the project archive: {i.filename}")
        if stat.S_ISLNK(i.external_attr >> 16):
            raise ProjectError(f"symbolic link refused in the project archive: {i.filename}")
        target = os.path.realpath(os.path.join(root, name))
        if target != root and not target.startswith(root + os.sep):
            raise ProjectError(f"member refused in the project archive: {i.filename}")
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
    # an archive made of a single directory (project/…): its root is that directory, like a cloned repository
    entries = [e for e in os.listdir(root) if not e.startswith("__MACOSX")]
    if len(entries) == 1 and os.path.isdir(os.path.join(root, entries[0])):
        return os.path.join(root, entries[0])
    return root


def clone_project(url, dest, revision=None, user=None):
    if not url.startswith("https://"):
        raise ProjectError("the project repository must be an https:// URL (no ssh, file or git://)")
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
    except Exception as e:  # dulwich raises various errors (HTTP, missing ref, authentication)
        msg = str(e).replace(password, "***") if password else str(e)
        raise ProjectError(f"cannot clone repository {url}: {e.__class__.__name__} {msg}"[:400])
    finally:
        err.close()
    return head


def publish(out_dir, uri, log):
    """Copies the files of ``out_dir`` under ``uri`` (s3://bucket/prefix), credentials from the environment
    (AWS_*, set by graal from the run Secret). Returns {relative path: uri}."""
    if not re.match(r"^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/.*)?$", uri):
        raise ProjectError(f"--publish expects s3://bucket/prefix, got {uri}")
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
            log(f"NOTE: Published: {rel} → {target}")
    return done


def main(argv=None):
    p = argparse.ArgumentParser(prog="graal-sas")
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run", help="run a SAS program")
    r.add_argument("program", help="main program (path in the project, or absolute)")
    r.add_argument("--out", default=None, help="output directory (listing.txt, status.json, files)")
    r.add_argument("--files", default=None, help="directory of the job files (INFILE, %INCLUDE)")
    r.add_argument("--secrets", default=None, help="job secrets file (unseal.properties)")
    r.add_argument("--dump-work", default=None, help="write the WORK tables as CSV (conformance bench)")
    r.add_argument("--autoexec", default=None, help="program run beforehand (LIBNAME, OPTIONS…)")
    r.add_argument("--project-zip", default=None, help="zip archive of the project, extracted before the run")
    r.add_argument("--project-git", default=None, help="https git repository of the project, cloned before the run")
    r.add_argument("--git-revision", default=None, help="branch, tag or commit (40 hex)")
    r.add_argument("--git-subdir", default=None, help="subfolder of the repository that is the project root")
    r.add_argument("--git-user", default=None, help="git user (password: GRAAL_GIT_PASSWORD)")
    r.add_argument("--project-dir", default=None, help="where to extract or clone the project")
    r.add_argument("--publish", default=None, help="s3://bucket/prefix where to copy the outputs at the end")
    r.add_argument("--no-listing-echo", action="store_true", help="do not copy the listing into the log")
    r.add_argument("--no-results-line", action="store_true", help="do not write the GRAAL_RUN_RESULTS line")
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
            return fail("--project-zip and --project-git are mutually exclusive")
        if a.project_zip or a.project_git:
            dest = a.project_dir or os.path.join(os.getcwd(), "project")
            if a.project_zip:
                project = unzip_project(a.project_zip, dest)
                print(f"NOTE: Project extracted from {os.path.basename(a.project_zip)} into {project}")
            else:
                head = clone_project(a.project_git, dest, a.git_revision, a.git_user)
                project = dest
                print(f"NOTE: Project cloned from {a.project_git} ({a.git_revision or 'default branch'}, "
                      f"commit {head})")
            if a.git_subdir:
                sub_dir = os.path.realpath(os.path.join(project, a.git_subdir))
                if not sub_dir.startswith(os.path.realpath(project)) or not os.path.isdir(sub_dir):
                    return fail(f"subfolder {a.git_subdir} does not exist in the project")
                project = sub_dir
            os.chdir(project)
    except ProjectError as e:
        return fail(str(e))

    program = a.program
    if not os.path.isabs(program) and project and not os.path.exists(program):
        return fail(f"main program {program} does not exist in the project")
    try:
        with open(program, encoding="utf-8", errors="replace") as f:
            text = f.read()
    except OSError as e:
        return fail(f"cannot read program {program} ({e.strerror})")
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
        except Exception as e:  # ProjectError, S3 errors (permissions, network): the run cannot claim to have succeeded
            print(f"ERROR: cannot publish the outputs to {a.publish}: {e.__class__.__name__} {e}"[:400])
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
