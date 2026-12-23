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
<#-- A workspace (ADR 0028): ONE container, the tool itself. No sidecar (oauth2-proxy,
     nginx, go-dnsmasq), no dedicated ServiceAccount, no Secret, no Ingress: graal-api serves the workspace on
     ITS host, `https://<id>.<workspaces domain>/`, after checking `/workspace/edit`, and
     adds to each request the DERIVED
     credential the tool expects (`toolCredential`). Without that credential, the tool refuses: 403 for
     Jupyter, `/login` for code-server, the sign-in page for RStudio (graal-auth-helper), 401 for Grafana
     (basic authentication), Superset (identity header bound to the credential) and Zeppelin (Shiro
     authcBasic); Metabase requires the session that graal-api opens with its local account. Never `--auth
     none`, never an empty token. The labels, affinity and environment supplied by the user are NOT
     rendered: the `graal.systems/run-id` label picks the NetworkPolicy, and a free `env` injected YAML. -->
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
        <#-- ADR 0053: the usage of an attached workspace counts in the metrics of its project. -->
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
        <#-- The kernel server of a session (ADR 0042 §5), a ConfigMap created by the scheduler, owned
             by this Deployment. Read-only. -->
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
          <#-- The image configuration, plus the relay guard (GRAAL_SUPERSET_CONFIG), written into /tmp
              (umask 077) then pointed to by SUPERSET_CONFIG_PATH. ENTRYPOINT (tini) kept. -->
          args:
            - /bin/bash
            - -c
            - umask 077 && printf '%s\n' "$GRAAL_SUPERSET_CONFIG" > "$SUPERSET_CONFIG_PATH" && exec /usr/local/bin/graal-superset-start
<#elseif workspace.type == 'zeppelin'>
          <#-- Shiro (authcBasic): a single user, `graal`, whose password is the derived credential.
              Without it, refusal to start. shiro.ini in a configuration directory under /tmp (umask 077), then
              the credential leaves the environment: the interpreters (user code) do not inherit it. -->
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
            <#-- code-server SHA256 method: the `code-server-session` cookie must equal
                exactly this string. graal-api injects it; the browser never sees it. -->
            - name: HASHED_PASSWORD
              value: "${toolCredential}"
<#elseif workspace.type == 'rstudio'>
            <#-- Checked by graal-auth-helper (--auth-pam-helper-path); without it, graal-rstudio-start
                refuses to start. graal-api opens the RStudio session on the workspace host. -->
            - name: GRAAL_TOOL_CREDENTIAL
              value: "${toolCredential}"
            - name: RSTUDIO_WWW_ADDRESS
              value: "0.0.0.0"
            - name: RSTUDIO_WWW_PORT
              value: "${toolPort?c}"
            - name: RSTUDIO_SECURE_COOKIES
              value: "1"
<#elseif workspace.type == 'kernel'>
            <#-- Required by graal_kernel_server.py on each request (Authorization: token …): only graal-api
                knows it, and only graal-api reaches the pod (NetworkPolicy of the workspace). -->
            - name: GRAAL_KERNEL_TOKEN
              value: "${toolCredential}"
            - name: GRAAL_KERNEL_PORT
              value: "${toolPort?c}"
<#elseif workspace.type == 'jupyter'>
            <#-- Read by jupyter_server (IdentityProvider.token): as a variable, not as an argument (`ps`). -->
            - name: JUPYTER_TOKEN
              value: "${toolCredential}"
<#elseif workspace.type == 'grafana'>
            <#-- Grafana BASIC authentication, a single account: `graal`, password = the derived credential.
                graal-api adds `Authorization: Basic …` to each request. No anonymous access, no auth.proxy (a user
                header can only be bound to an address, that of the graal-api pods changes), no JWT, no sign-up;
                sign-in form and sign-out hidden. Listens on 8080, all interfaces (the Service). -->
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
            <#-- AUTH_REMOTE_USER of the image, but the identity header is only trusted with the derived credential
                (X-Graal-Tool-Credential, compared in constant time): only graal-api knows it. Without a
                credential, Superset refuses to start. -->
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
                # graal (ADR 0028): Superset only admits the graal-api relay. The identity (X-Graal-User)
                # is only trusted when accompanied by the workspace's derived credential (X-Graal-Tool-Credential),
                # compared in constant time; without it, REMOTE_USER is erased and Superset answers 401.
                import hmac
                import os

                from superset_config import *  # noqa: F401,F403 -- the image configuration

                _CREDENTIAL = os.environ.get("GRAAL_TOOL_CREDENTIAL", "")
                if len(_CREDENTIAL) < 32:
                    raise RuntimeError("GRAAL_TOOL_CREDENTIAL missing or too short: Superset refuses to start")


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
            <#-- Metabase OSS has no identity header and no free SSO: a local account, bootstrapped BY graal-api at the
                first opening (/api/setup) with the derived credential as password, then a sign-in
                (/api/session) at each ticket exchange. The credential is never in the pod. -->
            - name: MB_JETTY_HOST
              value: "0.0.0.0"
            <#-- The heap follows the container limit: without this, the JVM took 25% (121 MB of 512M). -->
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
            <#-- The image rewrites any bind() on 0.0.0.0 to 127.0.0.1 (bind-loopback): the server therefore listens
                on the POD address, explicit. -->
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
            <#-- Zeppelin's WebSocket rejects an origin that is not its own: that of the workspace. -->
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
          <#-- cpu / memoryMb: the instance type raised to the tool's floor (KubernetesWorkspaceSchedulerAdapter#resources). -->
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
