<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le catalogue Iceberg `graal` d'un run Python (python, dask, ray, dbt, notebook ; lot 0, volet
     moteurs). Deux accès, tous deux par le NOM des tables, sans chemin S3 ni clé :
     - pyiceberg nu : PYICEBERG_HOME désigne /workspace/secrets/catalog/.pyiceberg.yaml, GÉNÉRÉ par
       l'init-container pull-secrets-and-files depuis la source unique iceberg.json (le jeton reste dans
       un fichier 0600, jamais dans l'environnement) : `pyiceberg.catalog.load_catalog()` rend `graal` ;
     - le module `graal` (templates/graal_catalog.py, écrit ici, sur PYTHONPATH — les workers dask et ray,
       processus enfants, l'importent aussi) : graal.read_table("t"), graal.write_table(df, "t"),
       graal.read_table_dask("t").
     Sans jeton : le module est là quand même et le dit à l'appel (CatalogUnavailable). -->
export GRAAL_CATALOG_CONFIG=${workspaceDir!"/workspace"}/secrets/iceberg.json
if [ -s ${workspaceDir!"/workspace"}/secrets/catalog/.pyiceberg.yaml ]; then
  export PYICEBERG_HOME=${workspaceDir!"/workspace"}/secrets/catalog
  echo "Catalogue Iceberg graal : load_catalog() de pyiceberg, et le module graal (graal.read_table(\"<table>\"))"
else
  echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
fi
mkdir -p /tmp/graal-catalog/python/graal
cat > /tmp/graal-catalog/python/graal/__init__.py <<'GRAAL_CATALOG_PY'
<#include "graal_catalog.py" parse=false>
GRAAL_CATALOG_PY
export PYTHONPATH="/tmp/graal-catalog/python${r"${PYTHONPATH:+:$PYTHONPATH}"}"
