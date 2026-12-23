#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Stamps the charts of a release: each image points at what the release has just published.

The repository stays NEUTRAL (`global.imageRegistry: ""`, pins of the operator who builds); it is the
PUBLISHED chart (oci://ghcr.io/graalsystems/charts) that carries the public registry and the release digests.
Called by .github/workflows/release.yml, `charts` job, on a disposable working copy:

    python3 dev/release/stamp.py --version 1.2.3 --registry ghcr.io/graalsystems \\
        --digests digests.json [--verify]

`digests.json`: {"graal/graal-api": "sha256:…", "graal/rabbitmq": "4.3.6@sha256:…", …} — one entry per published
image: built (tag = the release version) or copied from an upstream (`<upstream tag>@sha256:…`, kept as
is, the digest being that of the upstream). What is rewritten, comments excluded:
  - deploy/graal/values.yaml: `global.imageRegistry`; the `"graal-runtime/<n>:<tag>@sha256:<d>"` references;
    the `repository: <repository>` blocks followed by `tag:` / `digest:`; `edge.agentImage` (full reference);
  - deploy/keycloak/values.yaml: `keycloakx.image.repository` (FULL reference: the subchart does not prefix);
  - the Chart.yaml of deploy/{graal,keycloak,postgres,graal-runtime}: `version` (and `appVersion` of graal).
Refused (code 1) if a pinned image of the chart has no digest in the release: a published chart never
points at an image missing from the public registry. `--verify`: dry-run check, without writing.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parents[2]
DIGEST_RX = re.compile(r"^(?:([A-Za-z0-9._-]+)@)?(sha256:[0-9a-f]{64})$")
# "graal-runtime/<name>:<tag>@sha256:<hex>" (or graal/…), in quotes, in a value.
REF_RX = re.compile(r'"((?:graal|graal-runtime)/[a-z0-9._-]+):[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}"')
REPO_RX = re.compile(r"^(\s*)repository:\s*\"?((?:graal|graal-runtime)/[a-z0-9._-]+)\"?\s*$")
FIELD_RX = re.compile(r"^(\s*)(tag|digest):\s*.*$")
# Images that the chart names without pinning them and that the release does not publish (another repository
# builds them): left as they are, their block stays disabled by default.
OUTSIDE_RELEASE = {"graal/graal-site"}


def comment(line: str) -> bool:
    return line.lstrip().startswith("#")


def estampiller_graal(text_value: str, tags: dict, registry: str, digests: dict, seen_keys: set, gaps: list) -> str:
    lines = text_value.split("\n")
    output: list[str] = []
    block: tuple[str, str] | None = None  # (indentation of the image block, repository) while at it
    for line in lines:
        if comment(line):
            output.append(line)
            continue
        if re.match(r'^  imageRegistry:\s*""\s*$', line):
            line = f'  imageRegistry: "{registry}"'
            seen_keys.add("global.imageRegistry")
        if re.match(r'^  agentImage:\s*""\s*$', line):
            depot = "graal-runtime/edge-agent"
            if depot in digests:
                line = f'  agentImage: "{registry}/{depot}@{digests[depot]}"'
                seen_keys.add(depot)
            else:
                gaps.append(f"edge.agentImage ({depot})")

        def replace_text(m: re.Match) -> str:
            depot = m.group(1)
            if depot not in digests:
                gaps.append(depot)
                return m.group(0)
            seen_keys.add(depot)
            return f'"{depot}:{tags[depot]}@{digests[depot]}"'

        line = REF_RX.sub(replace_text, line)
        m = REPO_RX.match(line)
        if m:
            block = (m.group(1), m.group(2))
            if block[1] not in digests and block[1] not in OUTSIDE_RELEASE:
                gaps.append(block[1])
            output.append(line)
            continue
        if block is not None:
            c = FIELD_RX.match(line)
            if c and c.group(1) == block[0]:
                depot = block[1]
                if depot in digests:
                    seen_keys.add(depot)
                    value = tags[depot] if c.group(2) == "tag" else digests[depot]
                    line = f'{c.group(1)}{c.group(2)}: "{value}"'
            elif line.strip() and (len(line) - len(line.lstrip())) < len(block[0]):
                block = None
        output.append(line)
    return "\n".join(output)


def estampiller_keycloak(text_value: str, version: str, registry: str, digests: dict, seen_keys: set, gaps: list) -> str:
    depot = "graal-runtime/keycloak"
    if depot not in digests:
        gaps.append(depot)
        return text_value
    lines = text_value.split("\n")
    i_repo = next((i for i, l in enumerate(lines) if re.match(r'^    repository:\s*""\s*$', l)), None)
    if i_repo is None:
        gaps.append("keycloakx.image.repository (line `repository: \"\"` not found)")
        return text_value
    lines[i_repo] = f'    repository: "{registry}/{depot}"'
    for i in range(i_repo + 1, min(i_repo + 12, len(lines))):
        if re.match(r"^    tag:", lines[i]):
            lines[i] = f'    tag: "{version}"'
        elif re.match(r"^    digest:", lines[i]):
            lines[i] = f'    digest: "{digests[depot]}"'
            break
    seen_keys.add(depot)
    return "\n".join(lines)


def estampiller_chart_yaml(text_value: str, version: str, app_version: bool) -> str:
    text_value = re.sub(r"(?m)^version:.*$", f"version: {version}", text_value)
    if app_version:
        text_value = re.sub(r"(?m)^appVersion:.*$", f'appVersion: "{version}"', text_value)
    return text_value


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--version", required=True, help="SemVer version of the release, without `v`")
    ap.add_argument("--registry", required=True, help="public registry, e.g. ghcr.io/graalsystems")
    ap.add_argument("--digests", required=True, type=Path, help="JSON repository → sha256:… of the published images")
    ap.add_argument("--root", type=Path, default=ROOT_DIR)
    ap.add_argument("--verify", action="store_true", help="dry-run check: writes nothing")
    a = ap.parse_args()

    if not re.fullmatch(r"\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?", a.version):
        print(f"invalid version: {a.version!r} (SemVer expected, without `v`)", file=sys.stderr)
        return 1
    raw = json.loads(a.digests.read_text())
    bad = [k for k, v in raw.items() if not DIGEST_RX.match(v)]
    if bad:
        print(f"invalid digests: {bad}", file=sys.stderr)
        return 1
    # repository → digest; repository → tag (the version, except a copy of an upstream that keeps its tag).
    digests = {k: DIGEST_RX.match(v).group(2) for k, v in raw.items()}
    tags = {k: DIGEST_RX.match(v).group(1) or a.version for k, v in raw.items()}

    seen_keys: set[str] = set()
    gaps: list[str] = []
    file_list = {
        "deploy/graal/values.yaml": lambda t: estampiller_graal(t, tags, a.registry, digests, seen_keys, gaps),
        "deploy/keycloak/values.yaml": lambda t: estampiller_keycloak(t, a.version, a.registry, digests, seen_keys, gaps),
        "deploy/graal/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, True),
        "deploy/keycloak/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
        "deploy/postgres/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
        "deploy/graal-runtime/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
    }
    new_items = {file_or_url_path: f((a.root / file_or_url_path).read_text()) for file_or_url_path, f in file_list.items()}
    if "global.imageRegistry" not in seen_keys:
        gaps.append('global.imageRegistry (line `imageRegistry: ""` not found)')
    if gaps:
        print("REFUSAL — pinned in the chart, missing from the release:", file=sys.stderr)
        for m in sorted(set(gaps)):
            print(f"  - {m}", file=sys.stderr)
        return 1
    useless = sorted(set(digests) - seen_keys)
    if not a.verify:
        for file_or_url_path, text_value in new_items.items():
            (a.root / file_or_url_path).write_text(text_value)
    print(f"stamped {a.version} on {a.registry}: {len(seen_keys) - 1} images"
          + (f"; published without reference in the charts: {', '.join(useless)}" if useless else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
