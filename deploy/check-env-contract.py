#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Le chart et l'application parlent-ils le même dictionnaire ?

Ce contrôle existe parce que la réponse a été NON pendant tout le montage de la
plateforme, sans qu'aucun outil ne le dise. Sur les 22 clés du ConfigMap
`graal-api-config`, 4 étaient lues ; sur les 7 clés du garde `preflight`, 1 ; sur
les 2 clés `env:` du conteneur, ZÉRO. L'application démarrait quand même, et
`/actuator/health` répondait : une variable d'environnement que personne ne lit
ne produit aucune erreur, et un placeholder `${VAR:defaut}` dont la variable
manque prend son défaut en silence. Le pod visait `localhost:5432`.

Ni `helm lint`, ni `kubeconform`, ni `check-rendered.py` ne peuvent voir ça : les
objets étaient parfaitement bien formés et parfaitement admissibles. Il faut
confronter le RENDU à la SOURCE de l'application.

    helm template … | deploy/check-env-contract.py --name <chart/env>

Trois confrontations, chacune sur un écart qui s'est déjà produit :

  1. ÉMIS SANS LECTEUR — une variable posée dans le ConfigMap ou en `env:` du
     conteneur `api` qu'aucun `${…}` de l'application ne résout. Symptôme réel :
     `POSTGRES_HOST`, qui laissait la base par défaut.
  2. LU SANS DÉFAUT ET NON ÉMIS — un placeholder obligatoire que le chart ne
     fournit pas : le contexte Spring refuse de démarrer sur
     « Could not resolve placeholder ». C'est la seule catégorie qui casse
     BRUYAMMENT, et donc la seule qu'on ne découvre pas trop tard.
  3. CLÉ DE COFFRE HORS CONTRAT — un `secretKeyRef` ou un
     `api.requiredSecretKeys` qui nomme une clé absente de `backend/ENV.md`.
     L'opérateur Infisical ne signale pas une clé absente : il matérialise
     « <no value> ». Une clé hors contrat est donc garantie fausse, en silence.

LECTURE SEULE sur `backend/` : ce script n'écrit rien, il lit la source comme
référence. Le sens de l'alignement est déjà tranché — c'est le chart qui suit
l'application.
"""
import argparse
import os
import re
import sys

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML manquant : `pip install pyyaml` ou `uv run --with pyyaml`.")

# ── La SOURCE DE VÉRITÉ, côté application ────────────────────────────────────
# Les deux fichiers où vivent tous les placeholders d'environnement du
# monolithe. `graal-defaults.yml` est importé par `application.yml`
# (`spring.config.import`), et chacune de ses lignes correspond à un
# « Could not resolve placeholder » rencontré à un démarrage RÉEL.
APP_CONFIG_FILES = (
    "backend/app/src/main/resources/application.yml",
    "backend/app/src/main/resources/graal-defaults.yml",
    # `feign-loopback.yml` en faisait partie (importé lui aussi par `spring.config.import`) ; il a
    # disparu avec les clients Feign au chantier C6 (2026-09-27). Le jour où un fichier est de
    # nouveau importé, il faut l'ajouter ici : un oubli serait invisible.
)
# Le code peut aussi nommer une variable d'environnement directement dans un
# `@Value`. Aujourd'hui il n'en existe aucun (tous les `@Value` visent des
# propriétés POINTÉES, résolues par les fichiers ci-dessus) — on balaie quand
# même, parce que le jour où il y en aura un, il sera invisible autrement.
#
# ⚠️ On ne balaie QUE le contenu des annotations `@Value`, et JAMAIS les sources
# de test. Le balayage naïf de tout le texte `.java` a produit un faux positif le
# 2026-09-25 : la javadoc de `SeedGraalContextTest` cite `{@code ${S3_ACCESS_KEY_ID}}`
# — sans le `:` qui marque un défaut — et le contrôle a conclu que l'application
# refuserait de démarrer. Un contrôle qui crie à tort est un contrôle qu'on finit
# par ignorer. Même piège que les commentaires des `.yml`, déjà traité plus bas.
JAVA_GLOBS = ("backend",)
JAVA_EXCLUS = ("/src/test/", "/target/")
VALUE_ANNOTATION = re.compile(r'@Value\s*\(\s*"([^"]*)"')

# `${NOM}` ou `${NOM:defaut}`. On capture aussi les imbrications
# (`${A:${B:}}`) : les deux noms comptent comme lus.
PLACEHOLDER = re.compile(r"\$\{([A-Z][A-Z0-9_]*)(:?)")
# `${graal.devices.api-endpoint:}` : les propriétés POINTÉES lues par un @Value
# (pour LUS_PAR_RELAXED_BINDING, plus bas).
PROPRIETE_POINTEE = re.compile(r"\$\{([a-z][a-z0-9.-]*)")
PROPRIETES_VALUE = set()

# ── Ce qui n'est PAS un placeholder de l'application, et c'est normal ────────
# Spring lit `SPRING_PROFILES_ACTIVE`, `LOGGING_LEVEL_…`, `MANAGEMENT_…` par
# relaxed binding : ces noms n'apparaissent dans AUCUN `${…}` du code, et
# pourtant ils configurent l'application. Idem `JAVA_TOOL_OPTIONS`, lu par la
# JVM avant tout code. Ils sont listés — pas ignorés : une faute de frappe sur
# un de ces préfixes reste invisible, et il faut le savoir en lisant le rapport.
PREFIXES_RELAXED = ("SPRING_", "MANAGEMENT_", "LOGGING_", "SERVER_")
NOMS_HORS_PLACEHOLDER = {"JAVA_TOOL_OPTIONS"}

# ── Dérogations : émis SANS lecteur, volontairement ──────────────────────────
# Chaque entrée est une dette explicite, pas un silence. Le contrôle échoue
# aussi quand une dérogation devient OBSOLÈTE (le backend s'est mis à lire la
# variable) : c'est lui qui vient alors demander de retirer la ligne.
EMIS_SANS_LECTEUR = {
}

# ── Lus par RELAXED BINDING, sans aucun `${NOM}` ─────────────────────────────
# Spring résout une propriété pointée depuis la variable d'environnement de même
# forme (`graal.devices.api-endpoint` ← `GRAAL_DEVICES_API_ENDPOINT`) même quand
# aucun fichier de configuration ne l'écrit en placeholder. NOM → propriété
# pointée ; le contrôle EXIGE que la propriété soit lue par un `@Value("${…}")`
# du code principal (sinon la ligne ment), et réclame le retrait de la ligne le
# jour où un placeholder `${NOM…}` apparaît dans application.yml.
LUS_PAR_RELAXED_BINDING = {
    "GRAAL_DEVICES_API_ENDPOINT": "graal.devices.api-endpoint",
}

# ── Lu par l'application, volontairement NON émis ────────────────────────────
# Toutes ces variables ont un défaut : leur absence ne casse rien, elle laisse
# une fonction éteinte. Ce qui serait grave, c'est de ne pas savoir LAQUELLE.
LU_SANS_EMISSION_ATTENDUE = {
    # ADR 0101 : identifiants temporaires des runs, émis SEULEMENT quand api.s3.sts.enabled (coupé par défaut :
    # le rendu par défaut est inchangé). Les plafonds sans valeur du chart prennent le défaut d'application.yml.
    **{f"GRAAL_STORAGE_STS_{k}": "STS des runs (ADR 0101) : émise seulement quand api.s3.sts.enabled ; sinon défaut d'application.yml (coupé)."
       for k in ("ENABLED", "ALLOW_UNTRUSTED", "ENDPOINT", "REGION", "ROLE_ARN", "ACCESS_KEY", "SECRET_KEY",
                 "MAX_CONCURRENT", "RATE_PER_SECOND", "MAX_DURATION", "CIRCUIT_FAILURES", "CIRCUIT_OPEN")},
    "GRAAL_LIQUIBASE_SKIP_WHEN_UNCHANGED":
        "Saut de Liquibase quand la base a déjà joué ces changelogs (ADR 0103) : vrai par défaut dans "
        "application.yml ; ne se pose à faux que le temps d'un démarrage, à la main (backend/ENV.md §2.2).",
    "GRAAL_IAM_DECLARED_IDENTITY_PROVIDERS":
        "Fournisseurs d'identité déclarés (ADR 0129) : émise seulement quand api.declaredIdentityProviders n'est pas "
        "vide ; sinon vide d'application.yml (rien n'est fait).",
    "GRAAL_LOG_LEVEL":
        "Niveau racine des journaux : émis seulement quand api.logging.level est posé ; vide = INFO d'application.yml.",
    "GRAAL_YARN_TOKEN_LIFETIME_SECONDS":
        "Pont YARN (ADR 0054) : durée de vie d'un jeton remis, défaut de application.yml (7 jours).",
    "GRAAL_YARN_APPLICATION_TIMEOUT_SECONDS":
        "Pont YARN (ADR 0054) : borne d'un run d'application, défaut de application.yml (4 h).",
    "KEYCLOAK_AUTH_ENDPOINT":
        "Repli legacy de GRAAL_KEYCLOAK_URL, que le chart émet. L'émettre "
        "aussi donnerait deux vérités pour la même URL.",
    "GRAAL_PLATFORM_DOCKER_CONFIG_JSON":
        "Volontairement VIDE. Le backend s'en sert pour poser un pull secret "
        "dans le namespace de run ; or les images de runtime vivent dans le "
        "projet Harbor PUBLIC `graal-runtime` et se tirent anonymement, "
        "justement pour que `graal-run` ne contienne aucun Secret lisible par "
        "le code d'utilisateur (deploy/CLAUDE.md, convention 4). Le câbler "
        "reviendrait à contredire cette règle.",
    "GRAAL_STARBURST_DOCKER_CONFIG_JSON":
        "Entrepôt Starburst non déployé en v1 (Trino arrive au S9). Même "
        "objection de fond que ci-dessus sur le pull secret.",
    "GRAAL_STARBURST_META_PROXY_VERSION":
        "Entrepôt Starburst non déployé en v1.",
    "GRAAL_STARBURST_REGISTRY_USERNAME":
        "Entrepôt Starburst non déployé en v1.",
    "GRAAL_STARBURST_REGISTRY_PASSWORD":
        "Entrepôt Starburst non déployé en v1.",
    "GRAAL_CANALS_TEAMS_WEBHOOK":
        "Canal Teams : aucune destination Teams n'existe pour graal. Poser une "
        "URL de webhook vide ou inventée ne donnerait qu'une fonction qui "
        "échoue à l'usage. À câbler le jour où un canal est décidé "
        "(`TEAMS_WEBHOOK_URL` existe déjà dans le coffre).",
    "GRAAL_PLATFORM_IPS":
        "Sens non établi : la valeur sert de `root` à des templates FreeMarker "
        "du scheduler, sans contrat écrit nulle part. Inventer une liste d'IP "
        "serait pire que la laisser vide. À instruire avec le backend.",
    "GRAAL_SEED_USER_PASSWORD":
        "Seeds Liquibase des données de démonstration, qui ne tournent pas "
        "(`spring.liquibase.enabled: false`).",
}


def _read(path, commentaire="#"):
    """Contenu d'un fichier, LIGNES DE COMMENTAIRE RETIRÉES.

    Sans ça, `application.yml` fait entrer un `${VAR}` fantôme dans la liste des
    variables lues : il est cité en exemple dans son propre en-tête (« toute
    valeur sensible est un placeholder ${VAR} »). Un contrôle qui invente une
    variable obligatoire inexistante échoue sur rien et finit par être ignoré.
    """
    with open(path, "r", encoding="utf-8") as fh:
        lignes = fh.read().splitlines()
    return "\n".join(l for l in lignes if not l.lstrip().startswith(commentaire))


def lues_par_application(root):
    """{NOM: a_un_defaut} — ce que l'application résout réellement.

    `a_un_defaut` False = placeholder OBLIGATOIRE : sans la variable, le
    contexte Spring ne démarre pas (« Could not resolve placeholder »).
    """
    lues = {}
    manquants = []
    for rel in APP_CONFIG_FILES:
        path = os.path.join(root, rel)
        if not os.path.exists(path):
            manquants.append(rel)
            continue
        for nom, deux_points in PLACEHOLDER.findall(_read(path)):
            # Un même nom peut apparaître deux fois, une avec défaut et une
            # sans : c'est la version SANS défaut qui commande.
            lues[nom] = lues.get(nom, True) and bool(deux_points)
    if manquants:
        sys.exit("check-env-contract : source introuvable — " + ", ".join(manquants)
                 + ". Ce contrôle n'a de sens que dans le dépôt complet ; "
                 "le lancer depuis la racine du dépôt.")

    # Balayage des @Value du code, pour les noms d'environnement écrits en dur.
    # On ne lit QUE l'intérieur des annotations, et jamais les sources de test :
    # un `${VAR}` cité dans une javadoc n'est pas une lecture, c'est une phrase.
    for sous_dossier in JAVA_GLOBS:
        base = os.path.join(root, sous_dossier)
        for dossier, _, fichiers in os.walk(base):
            chemin_norme = (dossier + os.sep).replace(os.sep, "/")
            if any(x in chemin_norme for x in JAVA_EXCLUS):
                continue
            for f in fichiers:
                if not f.endswith(".java"):
                    continue
                texte = _read(os.path.join(dossier, f), commentaire="//")
                for expression in VALUE_ANNOTATION.findall(texte):
                    for nom, deux_points in PLACEHOLDER.findall(expression):
                        lues[nom] = lues.get(nom, True) and bool(deux_points)
                    PROPRIETES_VALUE.update(PROPRIETE_POINTEE.findall(expression))
    return lues


def cles_du_coffre(root):
    """Les noms de clés Infisical déclarés par `backend/ENV.md` (le contrat)."""
    path = os.path.join(root, "backend/ENV.md")
    if not os.path.exists(path):
        return None
    # Les tables du contrat nomment la variable en tête de ligne, en `code`.
    return set(re.findall(r"^\|\s*`([A-Z][A-Z0-9_]*)`\s*\|", _read(path, commentaire="\x00"), re.M))


def emis_par_le_rendu(docs, deployment, conteneur):
    """(noms émis, clés de coffre référencées, clés du garde preflight).

    On ne regarde QUE le conteneur applicatif : la console et le moteur
    low-code ont leur propre dictionnaire (`/env.js`, `PORT`), qui n'a rien à
    voir avec les placeholders du backend.
    """
    configmaps = {
        (d.get("metadata") or {}).get("name"): (d.get("data") or {})
        for d in docs if d.get("kind") == "ConfigMap"
    }
    noms, cles_secret, cles_preflight = set(), set(), set()
    trouve = False
    # Le Secret APPLICATIF (Infisical). On le déduit du garde preflight, qui le
    # lit en entier : c'est le seul endroit du chart qui le nomme sans ambiguïté.
    # Les autres `secretKeyRef` du pod visent le Secret GÉNÉRÉ par l'opérateur
    # Zalando (clés `username` / `password`), qui n'a rien à voir avec le coffre
    # et ne doit surtout pas être confronté à `backend/ENV.md` (ADR 0003).
    secret_applicatif = None
    refs = []

    for doc in docs:
        if doc.get("kind") != "Deployment":
            continue
        if (doc.get("metadata") or {}).get("name") != deployment:
            continue
        pod = ((doc.get("spec") or {}).get("template") or {}).get("spec") or {}

        for c in (pod.get("containers") or []):
            if c.get("name") != conteneur:
                continue
            trouve = True
            for src in (c.get("envFrom") or []):
                if "configMapRef" in src:
                    noms |= set(configmaps.get(src["configMapRef"]["name"], {}))
                if "secretRef" in src:
                    # Le cas que cet alignement supprime : `envFrom` injecte les
                    # clés SOUS LEUR NOM DE COFFRE et ne sait pas renommer.
                    noms.add("__ENVFROM_SECRET__")
            for e in (c.get("env") or []):
                noms.add(e["name"])
                refs.append(((e.get("valueFrom") or {}).get("secretKeyRef") or {}))

        # Le garde preflight lit le Secret EN ENTIER : les clés qu'il nomme sont
        # donc des noms de COFFRE, pas des noms lus par l'application.
        for c in (pod.get("initContainers") or []):
            if c.get("name") != "preflight-secrets":
                continue
            for src in (c.get("envFrom") or []):
                if "secretRef" in src:
                    secret_applicatif = src["secretRef"]["name"]
            commande = " ".join(c.get("command") or [])
            m = re.search(r"for k in ([^;]+); do", commande)
            if m:
                cles_preflight |= set(m.group(1).split())

    if not trouve:
        sys.exit(f"check-env-contract : conteneur `{conteneur}` du Deployment "
                 f"`{deployment}` introuvable dans le rendu. Un contrôle qui ne "
                 "trouve pas sa cible passerait pour de mauvaises raisons.")
    for ref in refs:
        if ref.get("key") and ref.get("name") == secret_applicatif:
            cles_secret.add(ref["key"])
    return noms, cles_secret, cles_preflight


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default="<rendu>")
    ap.add_argument("--repo-root",
                    default=os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    ap.add_argument("--deployment", default="graal-api")
    ap.add_argument("--container", default="api")
    args = ap.parse_args()

    docs = [d for d in yaml.safe_load_all(sys.stdin) if isinstance(d, dict)]
    if not docs:
        sys.exit(f"{args.name} : le rendu est VIDE.")

    lues = lues_par_application(args.repo_root)
    contrat = cles_du_coffre(args.repo_root)
    noms, cles_secret, cles_preflight = emis_par_le_rendu(
        docs, args.deployment, args.container)

    erreurs, notes = [], []

    # 1 ─ émis sans lecteur
    relaxed = sorted(n for n in noms
                     if n.startswith(PREFIXES_RELAXED) or n in NOMS_HORS_PLACEHOLDER)
    if "__ENVFROM_SECRET__" in noms:
        erreurs.append(
            f"{args.container} : `envFrom: secretRef` est de retour. Il injecte "
            "les clés SOUS LEUR NOM DE COFFRE et ne sait pas renommer — c'est "
            "exactement ce qui faisait que 1 des 7 clés surveillées arrivait au "
            "bon endroit. Utiliser `api.secretEnv` (secretKeyRef nommés).")
        noms.discard("__ENVFROM_SECRET__")

    orphelines = sorted(n for n in noms
                        if n not in lues
                        and n not in relaxed
                        and n not in EMIS_SANS_LECTEUR
                        and n not in LUS_PAR_RELAXED_BINDING)
    for n in orphelines:
        erreurs.append(
            f"{n} : ÉMISE ET LUE PAR PERSONNE. Aucun `${{{n}}}` dans "
            f"{', '.join(APP_CONFIG_FILES)} ni dans un @Value. La poser ne "
            "configure rien et laisse croire le contraire — l'application prend "
            "son défaut. Soit c'est une faute de frappe, soit la clé doit "
            "partir, soit elle rejoint EMIS_SANS_LECTEUR avec sa raison.")

    # 1bis ─ dérogation devenue obsolète : le backend s'est mis à lire la clé
    for n, raison in sorted(EMIS_SANS_LECTEUR.items()):
        if n in lues:
            erreurs.append(
                f"{n} : DÉROGATION OBSOLÈTE — l'application la lit désormais. "
                "Retirer l'entrée de EMIS_SANS_LECTEUR de ce fichier et le "
                f"commentaire correspondant du ConfigMap. (Raison d'alors : "
                f"{raison[:80]}…)")

    # 1ter ─ lus par relaxed binding : la propriété pointée doit être lue, et la
    # ligne disparaître le jour où un placeholder la remplace
    for n, propriete in sorted(LUS_PAR_RELAXED_BINDING.items()):
        if n in lues:
            erreurs.append(
                f"{n} : LIGNE OBSOLÈTE de LUS_PAR_RELAXED_BINDING — un placeholder "
                f"`${{{n}…}}` existe désormais. Retirer la ligne de ce fichier.")
        elif n in noms and propriete not in PROPRIETES_VALUE:
            erreurs.append(
                f"{n} : émise pour `{propriete}`, qu'AUCUN @Value du code principal ne "
                "lit plus. La variable ne configure rien.")

    # 2 ─ lu sans défaut et non émis : le démarrage échoue
    for n, a_defaut in sorted(lues.items()):
        if n in noms:
            continue
        if not a_defaut:
            erreurs.append(
                f"{n} : LUE SANS DÉFAUT et non émise. Le contexte Spring "
                "refusera de démarrer — « Could not resolve placeholder ».")
        elif n not in LU_SANS_EMISSION_ATTENDUE:
            notes.append(
                f"{n} : lue par l'application, NON émise par le chart. Défaut "
                "vide ou inoffensif : rien n'échoue, la fonction est éteinte. "
                "La câbler, ou l'inscrire dans LU_SANS_EMISSION_ATTENDUE.")

    # 3 ─ clés de coffre hors contrat
    if contrat is None:
        notes.append("backend/ENV.md introuvable : les clés Infisical n'ont pas "
                     "été confrontées au contrat.")
    else:
        for n in sorted(cles_secret | cles_preflight):
            if n not in contrat:
                erreurs.append(
                    f"{n} : clé Infisical HORS CONTRAT `backend/ENV.md`. "
                    "L'opérateur Infisical ne signale pas une clé absente : il "
                    "matérialise « <no value> » et se déclare Ready. Une clé "
                    "hors contrat est donc garantie fausse, en silence.")

    # ── Rapport ──────────────────────────────────────────────────────────────
    alignees = sorted(n for n in noms if n in lues)
    print(f"{args.name} : {len(noms)} variables émises vers "
          f"{args.deployment}/{args.container} ; "
          f"{len(alignees)} alignées sur un placeholder de l'application, "
          f"{len(relaxed)} lues nativement par Spring/la JVM ({', '.join(relaxed)}), "
          f"{len(set(EMIS_SANS_LECTEUR) & noms)} sous dérogation, "
          f"{len(set(LUS_PAR_RELAXED_BINDING) & noms)} par relaxed binding "
          f"({', '.join(sorted(set(LUS_PAR_RELAXED_BINDING) & noms)) or '—'}).")
    print(f"{args.name} : {len(cles_secret)} clés de coffre renommées vers le "
          f"nom lu, {len(cles_preflight)} surveillées par le garde preflight.")
    for n in notes:
        print(f"  · {n}")

    if erreurs:
        print(f"\n{args.name} : {len(erreurs)} ÉCART(S) DE DICTIONNAIRE",
              file=sys.stderr)
        for e in erreurs:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    print(f"{args.name} : le chart et l'application parlent le même dictionnaire.")


if __name__ == "__main__":
    main()
