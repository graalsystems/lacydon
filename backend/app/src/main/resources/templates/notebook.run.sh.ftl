<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
#!/bin/bash
<#include "debug.sh.ftl">
<#-- Job NOTEBOOK (F3.4, ADR 0042 §4) : un .ipynb exécuté de bout en bout par nbclient, dans l'image
     jupyter. Les valeurs de l'utilisateur (chemin, noyau, expérience, paramètres, notebook inline)
     arrivent ENCODÉES (base64, calculé par l'ordonnanceur) ou entre apostrophes (`shq`) : aucune
     n'est interprétée par bash ni par FreeMarker. Le notebook exécuté et sa version HTML sont la
     sortie du run : artefacts d'un run MLflow du projet quand le suivi est branché (mlflow.env),
     résumé dans `run.metadata.results` (ligne GRAAL_RUN_RESULTS) dans tous les cas. -->
set -o pipefail
export HOME="${r"${HOME:-/tmp/graal-home}"}"
[ -w "$HOME" ] || export HOME=/tmp/graal-home
mkdir -p "$HOME" /tmp/graal-notebook /tmp/jupyter-runtime
export JUPYTER_RUNTIME_DIR=/tmp/jupyter-runtime
export PYTHONPATH="${workspaceDir!"/workspace"}:${workspaceDir!"/workspace"}/files${r"${PYTHONPATH:+:$PYTHONPATH}"}"
cd ${workspaceDir!"/workspace"}
<#include "mlflow.env.sh.ftl">
<#include "catalog.python.sh.ftl">
<#if notebookSourceB64?has_content>
printf '%s' ${shq(notebookSourceB64)} | base64 -d > /tmp/graal-notebook/input.ipynb
export GRAAL_NB_INPUT=/tmp/graal-notebook/input.ipynb
export GRAAL_NB_NAME=notebook.ipynb
<#else>
export GRAAL_NB_INPUT=${workspaceDir!"/workspace"}/${shq(notebookPath)}
export GRAAL_NB_NAME=${shq(notebookPath)}
</#if>
export GRAAL_NB_PARAMS_B64=${shq(notebookParamsB64)}
export GRAAL_NB_KERNEL=${shq(notebookKernel)}
export GRAAL_NB_CELL_TIMEOUT=${notebookCellTimeout?c}
export GRAAL_NB_EXPERIMENT=${shq(notebookExperiment)}
export GRAAL_NB_RUN_ID=${shq(run.id)}
export GRAAL_NB_JOB_ID=${shq(job.id)}
echo "Notebook : $GRAAL_NB_NAME (noyau $GRAAL_NB_KERNEL, $GRAAL_NB_CELL_TIMEOUT s par cellule)"
python3 - <<'PY'
import base64, json, os, pathlib, sys, traceback

import nbformat
from nbclient import NotebookClient
from nbclient.exceptions import CellExecutionError

source = os.environ["GRAAL_NB_INPUT"]
name = os.path.basename(os.environ.get("GRAAL_NB_NAME") or "notebook.ipynb")
params = json.loads(base64.b64decode(os.environ.get("GRAAL_NB_PARAMS_B64") or "e30=").decode("utf-8"))
out = pathlib.Path("/tmp/graal-notebook")
results = {"type": "notebook", "notebook": name}

nb = nbformat.read(source, as_version=4)
if params:
    # Comme papermill : une cellule « injected-parameters » juste après celle taguée « parameters »
    # (en tête s'il n'y en a pas). repr() : des littéraux Python, jamais du code concaténé.
    lines = ["# Paramètres injectés par graal (job notebook)"] + ["%s = %r" % (k, v) for k, v in params.items()]
    cell = nbformat.v4.new_code_cell("\n".join(lines))
    cell.metadata["tags"] = ["injected-parameters"]
    index = next((i + 1 for i, c in enumerate(nb.cells) if "parameters" in c.get("metadata", {}).get("tags", [])), 0)
    nb.cells.insert(index, cell)
    results["parameters"] = sorted(params)

error = None
client = NotebookClient(nb, timeout=int(os.environ.get("GRAAL_NB_CELL_TIMEOUT", "600")),
                        kernel_name=os.environ.get("GRAAL_NB_KERNEL") or "python3",
                        resources={"metadata": {"path": "${workspaceDir!"/workspace"}"}})
try:
    client.execute()
except CellExecutionError as e:
    error = str(e)[-4000:]
except Exception:  # noyau introuvable, délai dépassé…
    error = traceback.format_exc()[-4000:]

code_cells = [c for c in nb.cells if c.cell_type == "code"]
results["cells"] = len(code_cells)
results["executed"] = sum(1 for c in code_cells if c.get("execution_count"))
last = ""
for c in reversed(code_cells):
    texts = [o.get("text", "") for o in c.get("outputs", []) if o.get("output_type") == "stream"]
    texts += [o.get("data", {}).get("text/plain", "") for o in c.get("outputs", []) if o.get("output_type") in ("execute_result", "display_data")]
    if any(texts):
        last = "".join(t if isinstance(t, str) else "".join(t) for t in texts)
        break
results["last_output"] = last[-2000:]
if error:
    results["error"] = error[-2000:]

executed = out / ("executed-" + name)
nbformat.write(nb, str(executed))
html = out / (executed.stem + ".html")
try:
    from nbconvert import HTMLExporter
    body, _ = HTMLExporter().from_notebook_node(nb)
    html.write_text(body, encoding="utf-8")
except Exception as e:
    print("HTML non produit :", e, flush=True)
    html = None
results["outputs"] = [executed.name] + ([html.name] if html else [])

if os.environ.get("MLFLOW_TRACKING_URI"):
    try:
        import mlflow
        mlflow.set_experiment(os.environ.get("GRAAL_NB_EXPERIMENT") or "notebooks")
        with mlflow.start_run(run_name="notebook %s" % name) as run:
            mlflow.set_tag("notebook", name)
            for k, v in params.items():
                mlflow.log_param(k, str(v)[:500])
            mlflow.log_artifact(str(executed), artifact_path="notebook")
            if html:
                mlflow.log_artifact(str(html), artifact_path="notebook")
            mlflow.log_metric("cells_executed", results["executed"])
            if error:
                mlflow.set_tag("notebook.error", "true")
        results["mlflow_run_id"] = run.info.run_id
        results["experiment_id"] = run.info.experiment_id
        results["artifacts"] = "notebook/"
    except Exception as e:
        results["mlflow_error"] = str(e)[-500:]
else:
    results["mlflow"] = "absent : sorties non conservées hors du résumé"

print("GRAAL_RUN_RESULTS " + json.dumps(results, ensure_ascii=False), flush=True)
if error:
    print(error, file=sys.stderr, flush=True)
    sys.exit(1)
PY
