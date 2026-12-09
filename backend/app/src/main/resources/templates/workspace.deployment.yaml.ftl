<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un espace de travail (ADR 0028) : UN conteneur, l'outil lui-même. Ni sidecar (oauth2-proxy,
     nginx, go-dnsmasq), ni ServiceAccount dédié, ni Secret, ni Ingress : graal-api sert l'espace sur
     SON hôte, `https://<id>.<domaine des espaces>/`, après avoir vérifié `/workspace/edit`, et
     ajoute à chaque requête l'identifiant
     DÉRIVÉ que l'outil attend (`toolCredential`). Sans cet identifiant, l'outil refuse : 403 pour
     Jupyter, `/login` pour code-server, la page de connexion pour RStudio (graal-auth-helper), 401 pour Grafana
     (authentification basique), Superset (en-tête d'identité lié à l'identifiant) et Zeppelin (Shiro authcBasic) ;
     Metabase exige la session que graal-api ouvre avec son compte local. Jamais `--auth none`, jamais de jeton vide.
     Les labels, l'affinité et l'environnement fournis par l'utilisateur ne sont PAS rendus : le label
     `graal.systems/run-id` choisit la NetworkPolicy, et un `env` libre injectait du YAML. -->
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    instance_type: "${workspace.instanceType?json_string}"
    tenant_id: ${tenant.id}
    workspace_id: ${workspace.id}
    type: ${workspace.type}
    graal.systems/run-id: ${workspace.id}
spec:
  replicas: 1
  selector:
    matchLabels:
      app: ${name}
  template:
    metadata:
      labels:
        tenant_id: ${tenant.id}
        workspace_id: ${workspace.id}
<#if workspace.projectId?has_content>
        <#-- ADR 0053 : l'usage d'un espace rattaché compte dans les métriques de son projet. -->
        project_id: ${workspace.projectId}
</#if>
        app: ${name}
        graal.systems/run-id: ${workspace.id}
        graal.systems/tenant: "${tenant.id?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: workspace-volume
          emptyDir:
            sizeLimit: 10Gi
        - name: tmp
          emptyDir:
            sizeLimit: 1Gi
<#if workspace.type == 'kernel'>
        <#-- Le serveur de noyau d'une session (ADR 0042 §5), ConfigMap créée par l'ordonnanceur, possédée
             par ce Deployment. Lecture seule. -->
        - name: kernel-server
          configMap:
            name: ${name}-kernel
            defaultMode: 0444
</#if>
      containers:
        - name: workspace
          image: ${image}:${version}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext/></@indent>
<#if workspace.type == 'vscode'>
          args:
            - --auth
            - password
            - --bind-addr
            - 0.0.0.0:${toolPort?c}
            - --disable-telemetry
            - --disable-update-check
            - /home/coder/projects
<#elseif workspace.type == 'kernel'>
          args:
            - python3
            - /opt/graal/graal_kernel_server.py
<#elseif workspace.type == 'superset'>
          <#-- La configuration de l'image, plus le garde du relais (GRAAL_SUPERSET_CONFIG), écrite dans /tmp
               (umask 077) puis désignée par SUPERSET_CONFIG_PATH. ENTRYPOINT (tini) gardé. -->
          args:
            - /bin/bash
            - -c
            - umask 077 && printf '%s\n' "$GRAAL_SUPERSET_CONFIG" > "$SUPERSET_CONFIG_PATH" && exec /usr/local/bin/graal-superset-start
<#elseif workspace.type == 'zeppelin'>
          <#-- Shiro (authcBasic) : un seul utilisateur, `graal`, dont le mot de passe est l'identifiant dérivé.
               Sans lui, refus de démarrer. shiro.ini dans un dossier de configuration de /tmp (umask 077), puis
               l'identifiant sort de l'environnement : les interpréteurs (code de l'utilisateur) n'en héritent pas. -->
          args:
            - /bin/bash
            - -c
            - |-
              set -eu
              umask 077
              test "$(printf '%s' "$GRAAL_TOOL_CREDENTIAL" | wc -c)" -ge 32
              mkdir -p "$ZEPPELIN_CONF_DIR"
              cp -R /opt/zeppelin/conf/. "$ZEPPELIN_CONF_DIR"/
              printf '[users]\ngraal = %s, admin\n\n[roles]\nadmin = *\n\n[urls]\n/** = authcBasic\n' "$GRAAL_TOOL_CREDENTIAL" > "$ZEPPELIN_CONF_DIR/shiro.ini"
              unset GRAAL_TOOL_CREDENTIAL
              exec /opt/zeppelin/bin/zeppelin.sh
<#elseif workspace.type == 'jupyter'>
          args:
            - start-notebook.py
            - --ServerApp.ip=0.0.0.0
            - --ServerApp.port=${toolPort?c}
            - --ServerApp.allow_remote_access=True
            - --ServerApp.root_dir=/home/jovyan/work
</#if>
          env:
<#if workspace.type == 'vscode'>
            <#-- Méthode SHA256 de code-server : le cookie `code-server-session` doit valoir
                 exactement cette chaîne. graal-api l'injecte ; le navigateur ne la voit jamais. -->
            - name: HASHED_PASSWORD
              value: "${toolCredential}"
<#elseif workspace.type == 'rstudio'>
            <#-- Vérifié par graal-auth-helper (--auth-pam-helper-path) ; sans lui, graal-rstudio-start
                 refuse de démarrer. graal-api ouvre la session RStudio sur l'hôte de l'espace. -->
            - name: GRAAL_TOOL_CREDENTIAL
              value: "${toolCredential}"
            - name: RSTUDIO_WWW_ADDRESS
              value: "0.0.0.0"
            - name: RSTUDIO_WWW_PORT
              value: "${toolPort?c}"
            - name: RSTUDIO_SECURE_COOKIES
              value: "1"
<#elseif workspace.type == 'kernel'>
            <#-- Exigé par graal_kernel_server.py à chaque requête (Authorization: token …) : seul graal-api
                 le connaît, et seul graal-api joint le pod (NetworkPolicy de l'espace). -->
            - name: GRAAL_KERNEL_TOKEN
              value: "${toolCredential}"
            - name: GRAAL_KERNEL_PORT
              value: "${toolPort?c}"
<#elseif workspace.type == 'jupyter'>
            <#-- Lu par jupyter_server (IdentityProvider.token) : en variable, pas en argument (`ps`). -->
            - name: JUPYTER_TOKEN
              value: "${toolCredential}"
<#elseif workspace.type == 'grafana'>
            <#-- Authentification BASIQUE de Grafana, un seul compte : `graal`, mot de passe = l'identifiant dérivé.
                 graal-api ajoute `Authorization: Basic …` à chaque requête. Ni anonyme, ni auth.proxy (un en-tête
                 d'utilisateur ne se lie qu'à une adresse, celle des pods de graal-api change), ni JWT, ni inscription ;
                 formulaire de connexion et déconnexion masqués. Écoute sur 8080, toutes interfaces (le Service). -->
            - name: GF_SERVER_HTTP_ADDR
              value: "0.0.0.0"
            - name: GF_SERVER_HTTP_PORT
              value: "${toolPort?c}"
<#if workspace.publicUrl?has_content>
            - name: GF_SERVER_ROOT_URL
              value: "${workspace.publicUrl}"
</#if>
            - name: GF_PATHS_DATA
              value: "/home/graal/grafana/data"
            - name: GF_SECURITY_ADMIN_USER
              value: "graal"
            - name: GF_SECURITY_ADMIN_PASSWORD
              value: "${toolCredential}"
            - name: GF_SECURITY_COOKIE_SECURE
              value: "true"
            - name: GF_SECURITY_DISABLE_GRAVATAR
              value: "true"
            - name: GF_AUTH_BASIC_ENABLED
              value: "true"
            - name: GF_AUTH_ANONYMOUS_ENABLED
              value: "false"
            - name: GF_AUTH_PROXY_ENABLED
              value: "false"
            - name: GF_AUTH_JWT_ENABLED
              value: "false"
            - name: GF_AUTH_DISABLE_LOGIN_FORM
              value: "true"
            - name: GF_AUTH_DISABLE_SIGNOUT_MENU
              value: "true"
            - name: GF_USERS_ALLOW_SIGN_UP
              value: "false"
<#elseif workspace.type == 'superset'>
            <#-- AUTH_REMOTE_USER de l'image, mais l'en-tête d'identité n'est cru qu'avec l'identifiant dérivé
                 (X-Graal-Tool-Credential, comparé en temps constant) : seul graal-api le connaît. Sans
                 identifiant, Superset refuse de démarrer. -->
            - name: SUPERSET_BIND_ADDRESS
              value: "0.0.0.0"
            - name: SUPERSET_PORT
              value: "${toolPort?c}"
            - name: SUPERSET_HOME
              value: "/home/graal/superset"
            - name: SUPERSET_CONFIG_PATH
              value: "/tmp/graal_superset_config.py"
            - name: GRAAL_TOOL_CREDENTIAL
              value: "${toolCredential}"
            - name: GRAAL_SUPERSET_CONFIG
              value: |
                # graal (ADR 0028) : Superset n'admet que le relais graal-api. L'identite (X-Graal-User)
                # n'est crue qu'accompagnee de l'identifiant derive de l'espace (X-Graal-Tool-Credential),
                # compare en temps constant ; sans lui, REMOTE_USER est efface et Superset repond 401.
                import hmac
                import os

                from superset_config import *  # noqa: F401,F403 -- la configuration de l'image

                _CREDENTIAL = os.environ.get("GRAAL_TOOL_CREDENTIAL", "")
                if len(_CREDENTIAL) < 32:
                    raise RuntimeError("GRAAL_TOOL_CREDENTIAL absent ou trop court : Superset refuse de demarrer")


                class GraalRelayRemoteUserMiddleware:
                    def __init__(self, app):
                        self.app = app

                    def __call__(self, environ, start_response):
                        environ.pop("REMOTE_USER", None)
                        user = environ.pop("HTTP_X_GRAAL_USER", None)
                        given = environ.pop("HTTP_X_GRAAL_TOOL_CREDENTIAL", "")
                        if user and hmac.compare_digest(given.encode(), _CREDENTIAL.encode()):
                            environ["REMOTE_USER"] = user
                        return self.app(environ, start_response)


                ADDITIONAL_MIDDLEWARE = [GraalRelayRemoteUserMiddleware]
                SESSION_COOKIE_SECURE = True
<#elseif workspace.type == 'metabase'>
            <#-- Metabase OSS n'a ni en-tête d'identité ni SSO gratuit : un compte local, amorcé PAR graal-api à la
                 première ouverture (/api/setup) avec l'identifiant dérivé comme mot de passe, puis une connexion
                 (/api/session) à chaque échange de ticket. L'identifiant n'est jamais dans le pod. -->
            - name: MB_JETTY_HOST
              value: "0.0.0.0"
            <#-- Le tas suit la limite du conteneur : sans cela, la JVM prenait 25 % (121 Mo sur 512M). -->
            - name: JAVA_TOOL_OPTIONS
              value: "-XX:MaxRAMPercentage=75"
            - name: MB_JETTY_PORT
              value: "${toolPort?c}"
            - name: MB_DB_FILE
              value: "/home/graal/metabase/metabase.db"
            - name: MB_PLUGINS_DIR
              value: "/home/graal/metabase/plugins"
<#if workspace.publicUrl?has_content>
            - name: MB_SITE_URL
              value: "${workspace.publicUrl}"
</#if>
<#elseif workspace.type == 'zeppelin'>
            <#-- L'image réécrit tout bind() sur 0.0.0.0 vers 127.0.0.1 (bind-loopback) : le serveur écoute donc
                 sur l'adresse du POD, explicite. -->
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
            - name: ZEPPELIN_ADDR
              value: "$(POD_IP)"
            - name: ZEPPELIN_PORT
              value: "${toolPort?c}"
            - name: ZEPPELIN_CONF_DIR
              value: "/tmp/zeppelin/graal-conf"
<#if workspace.publicUrl?has_content>
            <#-- Le WebSocket de Zeppelin refuse une origine qui n'est pas la sienne : celle de l'espace. -->
            - name: ZEPPELIN_ALLOWED_ORIGINS
              value: "${workspace.publicUrl?remove_ending("/")}"
</#if>
            - name: GRAAL_TOOL_CREDENTIAL
              value: "${toolCredential}"
</#if>
            - name: GRAAL_TENANT
              value: "${tenant.id}"
            - name: GRAAL_WORKSPACE
              value: "${workspace.id}"
          ports:
            - name: http
              containerPort: ${toolPort?c}
              protocol: TCP
          readinessProbe:
            tcpSocket:
              port: ${toolPort?c}
            initialDelaySeconds: 5
            periodSeconds: 5
          <#-- cpu / memoryMb : le type d'instance relevé au plancher de l'outil (KubernetesWorkspaceSchedulerAdapter#resources). -->
          resources:
            limits:
              cpu: ${cpu?c}
              memory: ${memoryMb?c + 'M'}
            requests:
              cpu: ${cpu?c}
              memory: ${memoryMb?c + 'M'}
          volumeMounts:
            - name: tmp
              mountPath: /tmp
<#if workspace.type == 'vscode'>
            - name: workspace-volume
              mountPath: /home/coder/projects
<#elseif workspace.type == 'jupyter' || workspace.type == 'kernel'>
            - name: workspace-volume
              mountPath: /home/jovyan/work
<#elseif workspace.type == 'rstudio' || workspace.type == 'grafana' || workspace.type == 'superset' || workspace.type == 'metabase'>
            - name: workspace-volume
              mountPath: /home/graal
<#elseif workspace.type == 'zeppelin'>
            <#-- ZEPPELIN_NOTEBOOK_DIR=/workspace/notebook (image graal-runtime/zeppelin). -->
            - name: workspace-volume
              mountPath: /workspace
</#if>
<#if workspace.type == 'kernel'>
            - name: kernel-server
              mountPath: /opt/graal
              readOnly: true
</#if>
