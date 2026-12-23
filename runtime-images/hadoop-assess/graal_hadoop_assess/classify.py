# SPDX-License-Identifier: Apache-2.0
"""The classification of jobs, according to the "Where each component goes" table of the customer method
(docs/strategy/hadoop-exit.md §4). Four classes, never another:

- ``bridge``: runs AS IS through graal's YARN bridge (no code change);
- ``native``: moves to a graal job type (``hive``, ``apachesqoop``, ``flink``, workflow…);
- ``rewrite``: to be rewritten (Pig, YARN type that the table does not know);
- ``out_of_scope``: outside the product (Livy, LLAP, long-running YARN services).

The classification is based on what YARN and Oozie say (application type, name, action type): it is an
ESTIMATE, to be reviewed with the customer (method, phase 0). A job with no clue falls into the most
cautious class left to it, with the reason written.
"""

import re

CLASSES = ("bridge", "native", "rewrite", "out_of_scope")
LABELS = {
    "bridge": "bridge as is",
    "native": "native type",
    "rewrite": "to rewrite",
    "out_of_scope": "out of scope",
}
# A YARN application launched by Oozie (the launcher of an action): counted with Oozie, not as a job.
ORCHESTRATION = "orchestration"

_HIVE_QUERY = re.compile(r"^\s*(insert|select|create|with|from|alter|drop|merge|update|delete)\b", re.IGNORECASE)


def classify_application(app):
    """``(class, graal target, reason)`` of a ResourceManager application (``/ws/v1/cluster/apps``)."""
    kind = (app.get("applicationType") or "").strip().upper()
    name = (app.get("name") or "").strip()
    lower = name.lower()
    if lower.startswith("oozie:launcher") or lower.startswith("oozie:action"):
        return ORCHESTRATION, "workflow", "launcher of an Oozie action"
    if lower.startswith("piglatin:") or lower.startswith("pig:"):
        return "rewrite", "spark", "Pig script: no Pig in graal, rewrite in Spark or in low-code"
    if kind == "SPARK":
        if lower.startswith("livy-session") or lower.startswith("livy-batch"):
            return "out_of_scope", None, "Livy session: no Livy in graal (the client submits through the bridge or the API)"
        if "thrift jdbc/odbc server" in lower:
            return "native", "trino", "Spark Thrift server: SQL queries move to Trino"
        return "bridge", "spark", "Spark on YARN: YARN bridge without change, then spark job"
    if kind == "MAPREDUCE":
        if lower.endswith(".jar") or "sqoop" in lower:
            return "native", "apachesqoop", "Sqoop import or export: apachesqoop type (Spark JDBC facade)"
        if _HIVE_QUERY.match(name) or "(stage-" in lower:
            return "native", "hive", "Hive query on MapReduce: hive type (HiveQL compatibility review)"
        return "bridge", "apachemapreduce", "MapReduce: YARN bridge without change, then apachemapreduce type"
    if kind == "TEZ":
        return "native", "hive", "Hive on Tez: hive type (spark-sql), HiveQL compatibility review"
    if kind in ("APACHE FLINK", "FLINK"):
        return "native", "flink", "Flink on YARN: flink type"
    if kind in ("YARN-SERVICE", "ORG-APACHE-SLIDER") or lower.startswith("llap"):
        return "out_of_scope", None, "long-running YARN service (LLAP, Slider): outside the product"
    label = kind or "without type"
    return "rewrite", None, f"YARN type '{label}' absent from the table: to be examined, rewrite by default"


# The Oozie translator (lot H5) is not delivered: the translatable share is ESTIMATED per action type.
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
    "distcp": (True, "HDFS → S3 copy (H3)"),
    "pig": (False, None),
    "ssh": (False, None),
    "git": (False, None),
}
# The control nodes of a workflow (graal has its own: dependencies, ConditionTask).
OOZIE_CONTROL = {":start:", ":end:", ":kill:", "decision", "fork", "join", "switch"}


def classify_oozie_action(action_type):
    """``(translatable, target)`` for an Oozie action type; ``None`` for a control node."""
    kind = (action_type or "").strip().lower()
    if kind in OOZIE_CONTROL:
        return None
    return OOZIE_ACTIONS.get(kind, (False, None))


_VARIABLE = re.compile(r"\d+")


def family(name):
    """The name of a recurring job without its variable parts (dates, numbers): ``load_2026-10-29`` →
    ``load_#-#-#``. Used to group the runs of the same job."""
    return _VARIABLE.sub("#", (name or "").strip())[:120] or "(unnamed)"
