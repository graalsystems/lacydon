<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le lanceur Dask local, écrit dans /tmp/graal_dask_run.py par dask.run.sh : un FICHIER, pas un
     script lu sur stdin — les workers (multiprocessing « spawn ») réimportent __main__, ce qu'un
     `python3 -` ne permet pas (runtime-images/README.md, « dask, ray »). Il ne reçoit les valeurs de
     l'utilisateur que par l'environnement et argv. Sortie : le code du programme ; si la fonction
     appelée rend une valeur JSON (≤ 16 Kio), elle est remontée dans le run (ligne GRAAL_RUN_RESULTS,
     relue par RunEventWatcher). -->
<#noparse>
import importlib
import json
import os
import runpy
import sys

from dask.distributed import Client, LocalCluster


def results(value):
    try:
        payload = json.dumps({"type": "dask", "result": value}, separators=(",", ":"), default=str)
    except (TypeError, ValueError):
        return
    if len(payload) <= 16384:
        print("GRAAL_RUN_RESULTS " + payload, flush=True)


def main():
    cpus = int(os.environ.get("GRAAL_CPUS", "1"))
    memory = os.environ.get("GRAAL_DASK_MEMORY_LIMIT", "auto")
    package = os.environ.get("GRAAL_DASK_PACKAGE") or None
    module = os.environ.get("GRAAL_DASK_MODULE") or None
    function = os.environ.get("GRAAL_DASK_FUNCTION") or None
    path = os.environ.get("GRAAL_FILE") or None
    args = sys.argv[1:]
    with LocalCluster(n_workers=1, threads_per_worker=cpus, processes=True, memory_limit=memory,
                      dashboard_address=None,
                      local_directory=os.environ.get("DASK_TEMPORARY_DIRECTORY", "/tmp/dask")) as cluster, \
            Client(cluster) as client:
        os.environ["DASK_SCHEDULER_ADDRESS"] = cluster.scheduler_address
        print(f"graal dask local : scheduler {cluster.scheduler_address}, 1 worker, {cpus} thread(s), "
              f"memory_limit {memory}", flush=True)
        if function:
            if not module:
                raise SystemExit("dask : function_name exige module_name")
            loaded = importlib.import_module("." + module, package) if package else importlib.import_module(module)
            results(getattr(loaded, function)(client, *args))
        elif module:
            name = package + "." + module if package and not module.startswith(package + ".") else module
            sys.argv = [name] + args
            runpy.run_module(name, run_name="__main__", alter_sys=True)
        elif path:
            target = path if os.path.isabs(path) else os.path.join("/workspace", path)
            sys.argv = [target] + args
            runpy.run_path(target, run_name="__main__")
        else:
            raise SystemExit("dask : ni module_name ni file")


if __name__ == "__main__":
    main()
</#noparse>
