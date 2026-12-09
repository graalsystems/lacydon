# SPDX-License-Identifier: Apache-2.0
"""Le classement des traitements, selon la table « Où va chaque brique » de la méthode client
(docs/strategie/sortie-hadoop.md §4). Quatre classes, jamais d'autre :

- ``bridge`` : tourne TEL QUEL par le pont YARN de graal (aucun changement de code) ;
- ``native`` : se reprend dans un type de job graal (``hive``, ``apachesqoop``, ``flink``, workflow…) ;
- ``rewrite`` : à réécrire (Pig, type YARN que la table ne connaît pas) ;
- ``out_of_scope`` : hors produit (Livy, LLAP, services YARN de longue durée).

Le classement se fait sur ce que YARN et Oozie disent (type d'application, nom, type d'action) : c'est une
ESTIMATION, à revoir avec le client (méthode, phase 0). Un traitement sans indice tombe dans la classe la plus
prudente qui lui reste, avec la raison écrite.
"""

import re

CLASSES = ("bridge", "native", "rewrite", "out_of_scope")
LABELS = {
    "bridge": "pont tel quel",
    "native": "type natif",
    "rewrite": "à réécrire",
    "out_of_scope": "hors périmètre",
}
# Une application YARN lancée par Oozie (le lanceur d'une action) : comptée avec Oozie, pas comme un traitement.
ORCHESTRATION = "orchestration"

_HIVE_QUERY = re.compile(r"^\s*(insert|select|create|with|from|alter|drop|merge|update|delete)\b", re.IGNORECASE)


def classify_application(app):
    """``(classe, cible graal, raison)`` d'une application du ResourceManager (``/ws/v1/cluster/apps``)."""
    kind = (app.get("applicationType") or "").strip().upper()
    name = (app.get("name") or "").strip()
    lower = name.lower()
    if lower.startswith("oozie:launcher") or lower.startswith("oozie:action"):
        return ORCHESTRATION, "workflow", "lanceur d'une action Oozie"
    if lower.startswith("piglatin:") or lower.startswith("pig:"):
        return "rewrite", "spark", "script Pig : pas de Pig dans graal, réécriture en Spark ou en low-code"
    if kind == "SPARK":
        if lower.startswith("livy-session") or lower.startswith("livy-batch"):
            return "out_of_scope", None, "session Livy : pas de Livy dans graal (le client soumet par le pont ou l'API)"
        if "thrift jdbc/odbc server" in lower:
            return "native", "trino", "serveur Thrift de Spark : les requêtes SQL passent à Trino"
        return "bridge", "spark", "Spark sur YARN : pont YARN sans changement, puis job spark"
    if kind == "MAPREDUCE":
        if lower.endswith(".jar") or "sqoop" in lower:
            return "native", "apachesqoop", "import ou export Sqoop : type apachesqoop (façade Spark JDBC)"
        if _HIVE_QUERY.match(name) or "(stage-" in lower:
            return "native", "hive", "requête Hive sur MapReduce : type hive (revue de compatibilité HiveQL)"
        return "bridge", "apachemapreduce", "MapReduce : pont YARN sans changement, puis type apachemapreduce"
    if kind == "TEZ":
        return "native", "hive", "Hive sur Tez : type hive (spark-sql), revue de compatibilité HiveQL"
    if kind in ("APACHE FLINK", "FLINK"):
        return "native", "flink", "Flink sur YARN : type flink"
    if kind in ("YARN-SERVICE", "ORG-APACHE-SLIDER") or lower.startswith("llap"):
        return "out_of_scope", None, "service YARN de longue durée (LLAP, Slider) : hors produit"
    label = kind or "sans type"
    return "rewrite", None, f"type YARN « {label} » absent de la table : à examiner, réécriture par défaut"


# Le traducteur Oozie (lot H5) n'est pas livré : la part traduisible est ESTIMÉE par type d'action.
OOZIE_ACTIONS = {
    "map-reduce": (True, "apachemapreduce"),
    "spark": (True, "spark"),
    "hive": (True, "hive"),
    "hive2": (True, "hive"),
    "sqoop": (True, "apachesqoop"),
    "shell": (True, "bash"),
    "java": (True, "jvm"),
    "sub-workflow": (True, "workflow"),
    "fs": (True, "bash"),
    "email": (True, "notification"),
    "distcp": (True, "copie HDFS → S3 (H3)"),
    "pig": (False, None),
    "ssh": (False, None),
    "git": (False, None),
}
# Les nœuds de contrôle d'un workflow (graal a les siens : dépendances, ConditionTask).
OOZIE_CONTROL = {":start:", ":end:", ":kill:", "decision", "fork", "join", "switch"}


def classify_oozie_action(action_type):
    """``(traduisible, cible)`` pour un type d'action Oozie ; ``None`` pour un nœud de contrôle."""
    kind = (action_type or "").strip().lower()
    if kind in OOZIE_CONTROL:
        return None
    return OOZIE_ACTIONS.get(kind, (False, None))


_VARIABLE = re.compile(r"\d+")


def family(name):
    """Le nom d'un traitement récurrent sans ses parties variables (dates, numéros) : ``load_2026-10-29`` →
    ``load_#-#-#``. Sert à regrouper les exécutions d'un même job."""
    return _VARIABLE.sub("#", (name or "").strip())[:120] or "(sans nom)"
