#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Do the chart and the application speak the same dictionary?

This check exists because the answer was NO throughout the whole build-up of the
platform, without any tool saying so. Of the 22 keys of the ConfigMap
`graal-api-config`, 4 were read; of the 7 keys of the `preflight` guard, 1; of
the 2 `env:` keys of the container, ZERO. The application started anyway, and
`/actuator/health` answered: an environment variable that nobody reads
produces no error, and a `${VAR:defaut}` placeholder whose variable
is missing silently takes its default. The pod was targeting `localhost:5432`.

Neither `helm lint`, nor `kubeconform`, nor `check-rendered.py` can see that: the
objects were perfectly well formed and perfectly admissible. The RENDER has to be
compared with the application SOURCE.

    helm template … | deploy/check-env-contract.py --name <chart/env>

Three comparisons, each on a gap that has already happened:

  1. EMITTED WITHOUT A READER — a variable set in the ConfigMap or in the `env:` of
     the `api` container that no `${…}` of the application resolves. Real symptom:
     `POSTGRES_HOST`, which left the database at its default.
  2. READ WITHOUT A DEFAULT AND NOT EMITTED — a mandatory placeholder that the chart
     does not provide: the Spring context refuses to start with
     "Could not resolve placeholder". It is the only category that breaks
     LOUDLY, and therefore the only one not discovered too late.
  3. VAULT KEY OUTSIDE THE CONTRACT — a `secretKeyRef` or an
     `api.requiredSecretKeys` that names a key absent from `backend/ENV.md`.
     The Infisical operator does not report a missing key: it materializes
     "<no value>". A key outside the contract is therefore guaranteed wrong, silently.

READ-ONLY on `backend/`: this script writes nothing, it reads the source as a
reference. The direction of the alignment is already decided — the chart follows
the application.
"""
import argparse
import os
import re
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML missing: `pip install pyyaml` or `uv run --with pyyaml`.")

# ── The SOURCE OF TRUTH, application side ────────────────────────────────────
# The two files where all the environment placeholders of the
# monolith live. `graal-defaults.yml` is imported by `application.yml`
# (`spring.config.import`), and each of its lines corresponds to a
# "Could not resolve placeholder" met on a REAL startup.
APP_CONFIG_FILES = (
    "backend/app/src/main/resources/application.yml",
    "backend/app/src/main/resources/graal-defaults.yml",
    # `feign-loopback.yml` was one of them (also imported through `spring.config.import`); it
    # disappeared with the Feign clients in workstream C6 (2026-09-27). The day a file is imported
    # again, it must be added here: an omission would be invisible.
)
# The code can also name an environment variable directly in a
# `@Value`. Today there is none (every `@Value` targets DOTTED
# properties, resolved by the files above) — we sweep anyway,
# because the day there is one, it will be invisible otherwise.
#
# ⚠️ We ONLY sweep the content of `@Value` annotations, and NEVER the test
# sources. A naive sweep of all the `.java` text produced a false positive on
# 2026-09-25: the javadoc of `SeedGraalContextTest` quotes `{@code ${S3_ACCESS_KEY_ID}}`
# — without the `:` that marks a default — and the check concluded that the application
# would refuse to start. A check that cries wolf is a check people end up
# ignoring. Same trap as the `.yml` comments, already handled further down.
JAVA_GLOBS = ("backend",)
JAVA_EXCLUDED = ("/src/test/", "/target/")
VALUE_ANNOTATION = re.compile(r'@Value\s*\(\s*"([^"]*)"')

# `${NAME}` or `${NAME:default}`. Nestings are also captured
# (`${A:${B:}}`): both names count as read.
PLACEHOLDER = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(:?)")
# `${graal.devices.api-endpoint:}`: the DOTTED properties read by a @Value
# (for READ_BY_RELAXED_BINDING, further down).
DOTTED_PROPERTY = re.compile(r"\$\{([a-z][a-z0-9.-]*)")
VALUE_PROPERTIES = set()

# ── What is NOT an application placeholder, and that is normal ────────
# Spring reads `SPRING_PROFILES_ACTIVE`, `LOGGING_LEVEL_…`, `MANAGEMENT_…` through
# relaxed binding: these names appear in NO `${…}` of the code, and
# yet they configure the application. Same for `JAVA_TOOL_OPTIONS`, read by the
# JVM before any code. They are listed — not ignored: a typo on
# one of these prefixes stays invisible, and you need to know that when reading the report.
PREFIXES_RELAXED = ("SPRING_", "MANAGEMENT_", "LOGGING_", "SERVER_")
NAMES_OUTSIDE_PLACEHOLDER = {"JAVA_TOOL_OPTIONS"}

# ── Waivers: emitted WITHOUT a reader, on purpose ──────────────────────────
# Each entry is an explicit debt, not a silence. The check also fails
# when a waiver becomes OBSOLETE (the backend started reading the
# variable): it is then the check that asks for the line to be removed.
EMITTED_WITHOUT_READER = {
}

# ── Read through RELAXED BINDING, without any `${NOM}` ─────────────────────────────
# Spring resolves a dotted property from the environment variable of the same
# shape (`graal.devices.api-endpoint` ← `GRAAL_DEVICES_API_ENDPOINT`) even when
# no configuration file writes it as a placeholder. NAME → dotted
# property; the check REQUIRES that the property be read by a `@Value("${…}")`
# in the main code (otherwise the line lies), and asks for the line to be removed the
# day a `${NOM…}` placeholder appears in application.yml.
READ_BY_RELAXED_BINDING = {
    "GRAAL_DEVICES_API_ENDPOINT": "graal.devices.api-endpoint",
}

# ── Read by the application, deliberately NOT emitted ────────────────────────────
# All these variables have a default: their absence breaks nothing, it leaves
# a feature off. What would be serious is not knowing WHICH one.
READ_WITHOUT_EMISSION_EXPECTED = {
    # ADR 0101: temporary credentials of the runs, emitted ONLY when api.s3.sts.enabled (off by default:
    # the default render is unchanged). Caps without a value in the chart take the application.yml default.
    **{f"GRAAL_STORAGE_STS_{k}": "STS of runs (ADR 0101): emitted only when api.s3.sts.enabled; otherwise the application.yml default (off)."
       for k in ("ENABLED", "ALLOW_UNTRUSTED", "ENDPOINT", "REGION", "ROLE_ARN", "ACCESS_KEY", "SECRET_KEY",
                 "MAX_CONCURRENT", "RATE_PER_SECOND", "MAX_DURATION", "CIRCUIT_FAILURES", "CIRCUIT_OPEN")},
    "GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED":
        "Liquibase skip when the database has already run these changelogs (ADR 0103): true by default in "
        "application.yml; only set to false for the duration of one startup, by hand (backend/ENV.md §2.2).",
    "GRAAL_MODULES_REMOVED":
        "Add-on modules removed on purpose (ADR 0130): emitted only when api.modules.removed is not empty, for the "
        "rollout that follows the removal; otherwise the empty application.yml value.",
    "GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS":
        "Declared identity providers (ADR 0129): emitted only when api.declaredIdentityProviders is not "
        "empty; otherwise the empty application.yml value (nothing is done).",
    "GRAAL_LOG_LEVEL":
        "Root log level: emitted only when api.logging.level is set; empty = INFO from application.yml.",
    "GRAAL_YARN_TOKEN_LIFETIME_SECONDS":
        "YARN bridge (ADR 0054): lifetime of an issued token, application.yml default (7 days).",
    "GRAAL_YARN_APPLICATION_TIMEOUT_SECONDS":
        "YARN bridge (ADR 0054): bound on an application run, application.yml default (4 h).",
    "KEYCLOAK_AUTH_ENDPOINT":
        "Legacy fallback of GRAAL_KEYCLOAK_URL, which the chart emits. Emitting it "
        "too would give two truths for the same URL.",
    "GRAAL_PLATFORM_DOCKER_CONFIG_JSON":
        "Intentionally EMPTY. The backend uses it to set a pull secret "
        "in the run namespace; but the runtime images live in the "
        "PUBLIC Harbor project `graal-runtime` and are pulled anonymously, "
        "precisely so that `graal-run` contains no Secret readable by "
        "user code (deploy/CLAUDE.md, convention 4). Wiring it "
        "would amount to contradicting this rule.",
    "GRAAL_STARBURST_DOCKER_CONFIG_JSON":
        "Starburst warehouse not deployed in v1 (Trino arrives at S9). Same "
        "fundamental objection as above about the pull secret.",
    "GRAAL_STARBURST_META_PROXY_VERSION":
        "Starburst warehouse not deployed in v1.",
    "GRAAL_STARBURST_REGISTRY_USERNAME":
        "Starburst warehouse not deployed in v1.",
    "GRAAL_STARBURST_REGISTRY_PASSWORD":
        "Starburst warehouse not deployed in v1.",
    "GRAAL_CANALS_TEAMS_WEBHOOK":
        "Teams channel: no Teams destination exists for graal. Setting an "
        "empty or invented webhook URL would only give a function that "
        "fails in use. To be wired the day a channel is decided "
        "(`TEAMS_WEBHOOK_URL` already exists in the vault).",
    "GRAAL_PLATFORM_IPS":
        "Meaning not established: the value serves as `root` for FreeMarker templates "
        "of the scheduler, with no contract written anywhere. Inventing a list of IPs "
        "would be worse than leaving it empty. To be investigated with the backend.",
    "GRAAL_SEED_USER_PASSWORD":
        "Liquibase seeds of the demo data, which do not run "
        "(`spring.liquibase.enabled: false`).",
}


def _read(path, comment="#"):
    """Content of a file, COMMENT LINES REMOVED.

    Without this, `application.yml` adds a phantom `${VAR}` to the list of
    variables read: it is quoted as an example in its own header ("every
    sensitive value is a ${VAR} placeholder"). A check that invents a
    nonexistent mandatory variable fails on nothing and ends up being ignored.
    """
    with open(path, "r", encoding="utf-8") as fh:
        lines = fh.read().splitlines()
    return "\n".join(l for l in lines if not l.lstrip().startswith(comment))


def read_by_application(root):
    """{NAME: has_a_default} — what the application actually resolves.

    `has_a_default` False = MANDATORY placeholder: without the variable, the
    Spring context does not start ("Could not resolve placeholder").
    """
    read_names = {}
    missing = []
    for rel in APP_CONFIG_FILES:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            missing.append(rel)
            continue
        for item_name, colon in PLACEHOLDER.findall(_read(path)):
            # The same name can appear twice, once with a default and once
            # without: the one WITHOUT a default wins.
            read_names[item_name] = read_names.get(item_name, True) and bool(colon)
    if missing:
        sys.exit("check-env-contract: source not found — " + ", ".join(missing)
                 + ". This check only makes sense in the complete repository; "
                 "run it from the repository root.")

    # Sweep of the code's @Value, for hard-coded environment names.
    # We ONLY read inside the annotations, and never the test sources:
    # a `${VAR}` quoted in a javadoc is not a read, it is a sentence.
    for subfolder in JAVA_GLOBS:
        base = os.path.join(root, subfolder)
        for folder, _, file_list in os.walk(base):
            normalized_path = (folder + os.sep).replace(os.sep, "/")
            if any(x in normalized_path for x in JAVA_EXCLUDED):
                continue
            for f in file_list:
                if not f.endswith(".java"):
                    continue
                text_value = _read(os.path.join(folder, f), comment="//")
                for expression in VALUE_ANNOTATION.findall(text_value):
                    for item_name, colon in PLACEHOLDER.findall(expression):
                        read_names[item_name] = read_names.get(item_name, True) and bool(colon)
                    VALUE_PROPERTIES.update(DOTTED_PROPERTY.findall(expression))
    return read_names


def vault_keys(root):
    """The Infisical key names declared by `backend/ENV.md` (the contract)."""
    path = os.path.join(root, "backend/ENV.md")
    if not os.path.exists(path):
        return None
    # The contract tables name the variable at the start of the line, as `code`.
    return set(re.findall(r"^\|\s*`([A-Z][A-Z0-9_]*)`\s*\|", _read(path, comment="\x00"), re.M))


def emitted_by_render(docs, deployment, container_spec):
    """(emitted names, referenced vault keys, preflight guard keys).

    We ONLY look at the application container: the console and the low-code
    engine have their own dictionary (`/env.js`, `PORT`), which has nothing to
    do with the backend placeholders.
    """
    configmaps = {
        (d.get("metadata") or {}).get("name"): (d.get("data") or {})
        for d in docs if d.get("kind") == "ConfigMap"
    }
    names, secret_keys, preflight_keys = set(), set(), set()
    found = False
    # The APPLICATION Secret (Infisical). It is deduced from the preflight guard, which reads
    # nothing else: it is the only place in the chart that names it unambiguously.
    # The other `secretKeyRef` of the pod target the Secret GENERATED by the Zalando
    # operator (keys `username` / `password`), which has nothing to do with the vault
    # and must above all not be compared with `backend/ENV.md` (ADR 0003).
    application_secret = None
    refs = []

    for doc in docs:
        if doc.get("kind") != "Deployment":
            continue
        if (doc.get("metadata") or {}).get("name") != deployment:
            continue
        pod = ((doc.get("spec") or {}).get("template") or {}).get("spec") or {}

        for c in (pod.get("containers") or []):
            if c.get("name") != container_spec:
                continue
            found = True
            for src in (c.get("envFrom") or []):
                if "configMapRef" in src:
                    names |= set(configmaps.get(src["configMapRef"]["name"], {}))
                if "secretRef" in src:
                    # The case this alignment removes: `envFrom` injects the
                    # keys UNDER THEIR VAULT NAME and cannot rename them.
                    names.add("__ENVFROM_SECRET__")
            for e in (c.get("env") or []):
                names.add(e["name"])
                refs.append(((e.get("valueFrom") or {}).get("secretKeyRef") or {}))

        # The preflight guard receives the keys it names as the Secret holds them: they are
        # VAULT names, not names read by the application.
        for c in (pod.get("initContainers") or []):
            if c.get("name") != "preflight-secrets":
                continue
            for e in (c.get("env") or []):
                ref = (e.get("valueFrom") or {}).get("secretKeyRef") or {}
                application_secret = ref.get("name") or application_secret
            command = " ".join(c.get("command") or [])
            m = re.search(r"for k in ([^;]+); do", command)
            if m:
                preflight_keys |= set(m.group(1).split())

    if not found:
        sys.exit(f"check-env-contract: container `{container_spec}` of Deployment "
                 f"`{deployment}` not found in the render. A check that does not "
                 "find its target would pass for the wrong reasons.")
    for ref in refs:
        if ref.get("key") and ref.get("name") == application_secret:
            secret_keys.add(ref["key"])
    return names, secret_keys, preflight_keys


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default="<rendered>")
    ap.add_argument("--repo-root",
                    default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    ap.add_argument("--deployment", default="graal-api")
    ap.add_argument("--container", default="api")
    args = ap.parse_args()

    docs = [d for d in yaml.safe_load_all(sys.stdin) if isinstance(d, dict)]
    if not docs:
        sys.exit(f"{args.name}: the render is EMPTY.")

    read_names = read_by_application(args.repo_root)
    contract = vault_keys(args.repo_root)
    names, secret_keys, preflight_keys = emitted_by_render(
        docs, args.deployment, args.container)

    errors, notes = [], []

    # 1 ─ emitted without a reader
    relaxed = sorted(n for n in names
                     if n.startswith(PREFIXES_RELAXED) or n in NAMES_OUTSIDE_PLACEHOLDER)
    if "__ENVFROM_SECRET__" in names:
        errors.append(
            f"{args.container}: `envFrom: secretRef` is back. It injects "
            "the keys UNDER THEIR VAULT NAME and cannot rename — this is "
            "exactly why only 1 of the 7 watched keys arrived at the "
            "right place. Use `api.secretEnv` (named secretKeyRef).")
        names.discard("__ENVFROM_SECRET__")

    orphans = sorted(n for n in names
                        if n not in read_names
                        and n not in relaxed
                        and n not in EMITTED_WITHOUT_READER
                        and n not in READ_BY_RELAXED_BINDING)
    for n in orphans:
        errors.append(
            f"{n}: EMITTED AND READ BY NOBODY. No `${{{n}}}` in "
            f"{', '.join(APP_CONFIG_FILES)} nor in an @Value. Setting it "
            "configures nothing and suggests otherwise — the application takes "
            "its default. Either it is a typo, or the key must "
            "go, or it joins EMITTED_WITHOUT_READER with its reason.")

    # 1bis ─ waiver now obsolete: the backend started reading the key
    for n, reason in sorted(EMITTED_WITHOUT_READER.items()):
        if n in read_names:
            errors.append(
                f"{n}: OBSOLETE WAIVER — the application now reads it. "
                "Remove the entry from EMITTED_WITHOUT_READER in this file and the "
                f"corresponding comment in the ConfigMap. (Reason at the time: "
                f"{reason[:80]}…)")

    # 1ter ─ read through relaxed binding: the dotted property must be read, and the
    # line must disappear the day a placeholder replaces it
    for n, property_name in sorted(READ_BY_RELAXED_BINDING.items()):
        if n in read_names:
            errors.append(
                f"{n}: OBSOLETE LINE of READ_BY_RELAXED_BINDING — a placeholder "
                f"`${{{n}…}}` now exists. Remove the line from this file.")
        elif n in names and property_name not in VALUE_PROPERTIES:
            errors.append(
                f"{n}: emitted for `{property_name}`, which NO @Value of the main code reads "
                "anymore. The variable configures nothing.")

    # 2 ─ read without a default and not emitted: startup fails
    for n, has_default in sorted(read_names.items()):
        if n in names:
            continue
        if not has_default:
            errors.append(
                f"{n}: READ WITHOUT DEFAULT and not emitted. The Spring context "
                "will refuse to start — 'Could not resolve placeholder'.")
        elif n not in READ_WITHOUT_EMISSION_EXPECTED:
            notes.append(
                f"{n}: read by the application, NOT emitted by the chart. Empty or "
                "harmless default: nothing fails, the feature is off. "
                "Wire it, or list it in READ_WITHOUT_EMISSION_EXPECTED.")

    # 3 ─ vault keys outside the contract
    if contract is None:
        notes.append("backend/ENV.md not found: the Infisical keys were not "
                     "checked against the contract.")
    else:
        for n in sorted(secret_keys | preflight_keys):
            if n not in contract:
                errors.append(
                    f"{n}: Infisical key OUTSIDE THE `backend/ENV.md` CONTRACT. "
                    "The Infisical operator does not report a missing key: it "
                    "materializes '<no value>' and declares itself Ready. A key "
                    "outside the contract is therefore guaranteed wrong, silently.")

    # ── Report ──────────────────────────────────────────────────────────────
    aligned = sorted(n for n in names if n in read_names)
    print(f"{args.name}: {len(names)} variables emitted to "
          f"{args.deployment}/{args.container}; "
          f"{len(aligned)} aligned on an application placeholder, "
          f"{len(relaxed)} read natively by Spring/the JVM ({', '.join(relaxed)}), "
          f"{len(set(EMITTED_WITHOUT_READER) & names)} under waiver, "
          f"{len(set(READ_BY_RELAXED_BINDING) & names)} by relaxed binding "
          f"({', '.join(sorted(set(READ_BY_RELAXED_BINDING) & names)) or '—'}).")
    print(f"{args.name}: {len(secret_keys)} vault keys renamed to the "
          f"name read, {len(preflight_keys)} watched by the preflight guard.")
    for n in notes:
        print(f"  · {n}")

    if errors:
        print(f"\n{args.name}: {len(errors)} DICTIONARY DISCREPANCY(IES)",
              file=sys.stderr)
        for e in errors:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    print(f"{args.name}: the chart and the application speak the same dictionary.")


if __name__ == "__main__":
    main()
