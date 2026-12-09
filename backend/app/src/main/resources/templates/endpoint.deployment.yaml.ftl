<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
<#-- Un endpoint de serving (F7.4, ADR 0063) : un Deployment à N répliques dans graal-run, sans CRD,
     sans Secret, sans ServiceAccount dédié, sans Ingress.
     - init `fetch-model` : télécharge l'archive de LA version du registre que sert l'endpoint, par
       graal-api (`/serving/<locataire>/<endpoint>/model.zip`, identifiant dérivé MODEL), l'extrait sans
       chemin absolu ni `..`, puis le prépare pour le serveur (`server`, choisi par le type) :
         mlserver   → `model-settings.json` (runtime MLflow de MLServer) ;
         tfserving  → le SavedModel le moins profond (`saved_model.pb`) sous /models/model/<version> ;
         torchserve → l'archive `.mar` la moins profonde, en /models/model.mar ;
       toujours dans l'image MLServer (Python), que l'image de TF Serving n'a pas ;
     - `server` : le serveur du type, sur 127.0.0.1:8080 — MLServer (MLSERVER_HOST), TorchServe
       (config.properties de l'image). TF Serving n'a AUCUNE option d'adresse : son REST écoute sur
       0.0.0.0:8080 (runtime-images/tfserving), joignable dans le pod et par ce que la NetworkPolicy
       admet (graal-api), jamais par le Service, qui ne porte que 8443 ;
     - `guard` : Envoy (unit-guard), seul port exposé (8443), qui n'admet que l'en-tête
       `Authorization: Bearer <identifiant dérivé SERVE>` — celui que présente graal-api, le relais — et le
       retire avant de relayer ; tout le reste : 401.
     Racine du conteneur en lecture seule ; /models et /tmp en emptyDir bornés. -->
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    instance_type: "${endpoint.instanceType?json_string}"
    tenant_id: ${tenant.id}
    project_id: ${project.id}
    endpoint_id: ${endpoint.id}
    graal.systems/run-id: ${endpoint.id}
spec:
  replicas: ${replicas?c}
  selector:
    matchLabels:
      app: ${name}
  template:
    metadata:
      labels:
        tenant_id: ${tenant.id}
        project_id: ${project.id}
        endpoint_id: ${endpoint.id}
        app: ${name}
        graal.systems/run-id: ${endpoint.id}
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${project.id?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: models
          emptyDir:
            sizeLimit: 4Gi
        - name: tmp
          emptyDir:
            <#-- TorchServe extrait l'archive .mar (poids compris) sous /tmp. -->
            sizeLimit: ${(server == "torchserve")?then("4Gi", "1Gi")}
      initContainers:
        - name: fetch-model
          image: ${mlserverImage}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          command: ["python3", "-I", "-c"]
          args:
            - |
              import json, os, pathlib, shutil, sys, urllib.request, zipfile
              dest = pathlib.Path("${(server == "mlserver")?then("/models/model", "/models/archive")}")
              dest.mkdir(parents=True, exist_ok=True)
              archive = "/models/model.zip"
              request = urllib.request.Request(os.environ["GRAAL_MODEL_URL"],
                                               headers={"X-Graal-Endpoint-Token": os.environ["GRAAL_MODEL_TOKEN"]})
              with urllib.request.urlopen(request, timeout=600) as response, open(archive, "wb") as out:
                  while True:
                      chunk = response.read(1 << 20)
                      if not chunk:
                          break
                      out.write(chunk)
              with zipfile.ZipFile(archive) as z:
                  for member in z.infolist():
                      path = pathlib.PurePosixPath(member.filename)
                      if path.is_absolute() or ".." in path.parts:
                          sys.exit("fetch-model: chemin refusé dans l'archive : " + member.filename)
                  z.extractall(dest)
              os.remove(archive)
              def shallowest(pattern):
                  found = sorted((p for p in dest.rglob(pattern) if p.is_file()), key=lambda p: (len(p.parts), str(p)))
                  return found[0] if found else None
<#if server == "tfserving">
              found = shallowest("saved_model.pb")
              if found is None:
                  sys.exit("fetch-model: aucun saved_model.pb (SavedModel TensorFlow) dans l'archive du modèle")
              source = found.parent
              version = source.name if source != dest and source.name.isdigit() else "1"
              base = pathlib.Path("/models/model")
              base.mkdir(parents=True, exist_ok=True)
              shutil.move(str(source), str(base / version))
              shutil.rmtree(dest, ignore_errors=True)
              print("fetch-model: SavedModel prêt dans", base / version, flush=True)
<#elseif server == "torchserve">
              found = shallowest("*.mar")
              if found is None:
                  sys.exit("fetch-model: aucune archive .mar (torch-model-archiver) dans l'archive du modèle")
              shutil.move(str(found), "/models/model.mar")
              shutil.rmtree(dest, ignore_errors=True)
              print("fetch-model: archive", found.name, "prête en /models/model.mar", flush=True)
<#else>
              roots = sorted((p.parent for p in dest.rglob("MLmodel")), key=lambda p: len(p.parts))
              if not roots:
                  sys.exit("fetch-model: aucun fichier MLmodel dans l'archive du modèle")
              with open("/models/model-settings.json", "w") as settings:
                  json.dump({"name": "model", "implementation": "mlserver_mlflow.MLflowRuntime",
                             "parameters": {"uri": str(roots[0])}}, settings)
              print("fetch-model: modèle prêt dans", roots[0], flush=True)
</#if>
          env:
            - name: GRAAL_MODEL_URL
              value: "${modelUrl?json_string}"
            - name: GRAAL_MODEL_TOKEN
              value: "${modelToken?json_string}"
          resources:
            limits:
              cpu: 500m
              memory: 512Mi
            requests:
              cpu: 100m
              memory: 128Mi
          volumeMounts:
            - name: models
              mountPath: /models
            - name: tmp
              mountPath: /tmp
      containers:
        - name: server
          image: ${serverImage}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
<#if server == "tfserving">
          <#-- Commande de l'image (tini → graal-tfserving-start) : gRPC en socket UNIX, REST sur 8080,
               modèle /models/model/<version>. -->
          env:
            - name: MODEL_BASE_PATH
              value: "/models"
            - name: MODEL_NAME
              value: "model"
            - name: TFS_REST_PORT
              value: "8080"
            - name: HOME
              value: "/tmp"
            - name: GRAAL_TENANT
              value: "${tenant.id}"
            - name: GRAAL_ENDPOINT
              value: "${endpoint.id}"
          readinessProbe:
            exec:
              command: ["sh", "-c", "curl -fsS http://127.0.0.1:8080/v1/models/model | grep -q AVAILABLE"]
            initialDelaySeconds: 5
            periodSeconds: 5
            timeoutSeconds: 3
          livenessProbe:
            exec:
              command: ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:8080/v1/models/model"]
            initialDelaySeconds: 60
            periodSeconds: 20
            timeoutSeconds: 5
<#elseif server == "torchserve">
          <#-- La commande de l'image (config.properties : tout sur 127.0.0.1, jeton TorchServe coupé, API
               d'enregistrement fermée), avec le seul modèle de l'endpoint, nommé `model`. -->
          args: ["torchserve", "--start", "--foreground", "--model-store", "/models", "--ts-config", "/etc/torchserve/config.properties", "--ncs", "--disable-token-auth", "--models", "model=model.mar"]
          env:
            - name: HOME
              value: "/tmp"
            - name: TEMP
              value: "/tmp"
            - name: LOG_LOCATION
              value: "/tmp/torchserve/logs"
            - name: METRICS_LOCATION
              value: "/tmp/torchserve/logs"
            - name: GRAAL_TENANT
              value: "${tenant.id}"
            - name: GRAAL_ENDPOINT
              value: "${endpoint.id}"
          readinessProbe:
            exec:
              command: ["sh", "-c", "curl -fsS http://127.0.0.1:8081/models/model | grep -q READY"]
            initialDelaySeconds: 10
            periodSeconds: 5
            timeoutSeconds: 3
          livenessProbe:
            exec:
              command: ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:8080/ping"]
            initialDelaySeconds: 120
            periodSeconds: 20
            timeoutSeconds: 5
<#else>
          args: ["mlserver", "start", "/models"]
          env:
          <@otelenv.env pad="            "/>
            - name: MLSERVER_HOST
              value: "127.0.0.1"
            - name: MLSERVER_HTTP_PORT
              value: "8080"
            - name: MLSERVER_GRPC_PORT
              value: "8081"
            - name: MLSERVER_METRICS_PORT
              value: "8082"
            - name: MLSERVER_METRICS_DIR
              value: "/tmp/mlserver-metrics"
            - name: MLSERVER_PARALLEL_WORKERS
              value: "1"
            <#-- MLServer crée ses environnements sous le répertoire courant (WORKDIR /home/graal), en lecture seule
                 sous PSA restricted : « OSError: Read-only file system: '/home/graal/.envs' », pod jamais prêt (dev, 2026-10-26). -->
            - name: MLSERVER_ENVIRONMENTS_DIR
              value: "/tmp/mlserver-envs"
            - name: HOME
              value: "/tmp"
            - name: MPLCONFIGDIR
              value: "/tmp/matplotlib"
            - name: GRAAL_TENANT
              value: "${tenant.id}"
            - name: GRAAL_ENDPOINT
              value: "${endpoint.id}"
          readinessProbe:
            exec:
              command: ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:8080/v2/health/ready"]
            initialDelaySeconds: 5
            periodSeconds: 5
            timeoutSeconds: 3
          livenessProbe:
            exec:
              command: ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:8080/v2/health/live"]
            initialDelaySeconds: 60
            periodSeconds: 20
            timeoutSeconds: 5
</#if>
          resources:
            limits:
              cpu: ${instanceTypes[endpoint.instanceType].cpus}
              memory: ${instanceTypes[endpoint.instanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[endpoint.instanceType].cpus}
              memory: ${instanceTypes[endpoint.instanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: models
              mountPath: /models
            - name: tmp
              mountPath: /tmp
        - name: guard
          image: ${guardImage}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          args: ["envoy", "--config-yaml", "${guardConfig?json_string}", "--disable-hot-restart", "--concurrency", "1", "--log-level", "warn"]
          ports:
            - name: http
              containerPort: 8443
              protocol: TCP
          readinessProbe:
            tcpSocket:
              port: 8443
            initialDelaySeconds: 2
            periodSeconds: 5
          resources:
            limits:
              cpu: 200m
              memory: 128Mi
            requests:
              cpu: 50m
              memory: 64Mi
          volumeMounts:
            - name: tmp
              mountPath: /tmp
