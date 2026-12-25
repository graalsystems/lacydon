{{/*
Upstreams and routes of the application host (console + API), shared by the platform
host (virtualserver-app.yaml) and by each CUSTOM DOMAIN of a tenant
(virtualserver-domains.yaml, F9.11, 2026-10-11): the same routes, to the character.
`graalAliasRedirect` (set by virtualserver-app.yaml for an ALIAS, `api.ingress.aliases`): the URL
of the canonical host; the `/` route (the console) then redirects there with a 301, without a console upstream.
*/}}
{{- define "graal.appVsUpstreamsRoutes" -}}
upstreams:
  - name: api
    service: {{ include "graal.fullname" . }}-api-svc
    port: 80
    buffering: false
    # Upload of code, wheels and datasets: no cap
    # here, the application decides.
    client-max-body-size: "0"
    # ⚠️ DELIBERATELY NO `next-upstream` ON NON-IDEMPOTENT METHODS,
    # even with several replicas (see api-deployment.yaml):
    # replaying a POST "launch this job" would create two runs.
    next-upstream: "error timeout"
    next-upstream-tries: 1
    keepalive: 32
    # The notification websocket and live log following keep a
    # connection open without a byte for long minutes. The nginx default
    # (60 s) would cut it, and the symptom on the console side would be "the logs
    # stop" — not an error.
    read-timeout: {{ .Values.api.ingress.longPollTimeout | quote }}
    send-timeout: {{ .Values.api.ingress.longPollTimeout | quote }}
{{- if and .Values.console.enabled (not .graalAliasRedirect) }}
  - name: console
    service: {{ include "graal.fullname" . }}-console-svc
    port: 80
    keepalive: 32
{{- end }}
{{- if .Values.edge.enabled }}
  # Edge broker (ADR 0085): MQTT 5 over WebSocket, web_mqtt in clear text behind this TLS. A
  # connection lives for hours: without this cap, NGINX would cut it after 60 s of silence (the
  # MQTT keep-alive is 60 s: the margin would be zero). No buffering: an MQTT message must
  # go out right away, not when a buffer is full. Never replayed on another pod.
  - name: edge
    service: {{ include "graal.fullname" . }}-edge-svc
    port: {{ .Values.edge.webMqttPort }}
    buffering: false
    read-timeout: {{ .Values.edge.ingress.readTimeout | quote }}
    send-timeout: {{ .Values.edge.ingress.readTimeout | quote }}
    next-upstream: "error"
    next-upstream-tries: 1
{{- if and .Values.edge.registry.enabled .graalPlatformHost }}
  # Image relay for sites (ADR 0099): layers up to ~1 GiB, relayed without buffering.
  - name: edge-registry
    service: {{ include "graal.fullname" . }}-edge-registry-svc
    port: {{ .Values.edge.registry.port }}
    buffering: false
    client-max-body-size: "1k"
    read-timeout: {{ .Values.edge.registry.readTimeout | quote }}
    send-timeout: {{ .Values.edge.registry.readTimeout | quote }}
    next-upstream: "error timeout"
    next-upstream-tries: 2
{{- end }}
{{- end }}
routes:
  # The Iceberg REST façade (ADR 0029) is INTERNAL: never served by the public host, even if a
  # route further down relays `/` to graal-api. graal-api refuses it too (X-Real-IP, decoded path).
  - path: "/iceberg"
    action:
      return:
        code: 404
        type: text/plain
        body: "Not Found"
  # The INTERNAL routes of graal-api (ADR 0085: the broker authentication hook,
  # `/internal/edge/broker/*`): refused here on EVERY host that relays to graal-api, console
  # turned off included (the `/` route then relays to the API). Rendered whether the edge is armed or not:
  # the route exists in graal-api in both cases. graal-api refuses it too (relay headers).
  - path: "/internal"
    action:
      return:
        code: 404
        type: text/plain
        body: "Not Found"
  # The questions of the tenants' SQL engines (ADR 0133) come from inside the cluster, never through a public host.
  # graal-api refuses them too (relay headers).
  - path: "/api/v1/lake-decisions"
    action:
      return:
        code: 404
        type: text/plain
        body: "Not Found"
{{- if .Values.edge.enabled }}
  # EXACT match: the `ws_path` path of web_mqtt, and nothing else to the broker.
  - path: "=/mqtt"
    action:
      pass: edge
{{- end }}
{{- if and .Values.edge.enabled .Values.edge.registry.enabled .graalPlatformHost }}
  # On the PLATFORM host only (`graalPlatformHost`, set by virtualserver-app.yaml),
  # never on a tenant's custom domain. The registry protocol imposes `/v2/` at the root of the host. The relay only serves
  # reads by digest of the public `graal-runtime` project there; everything else answers 404.
  - path: "/v2/"
    action:
      pass: edge-registry
{{- end }}
  # The API first: the prefixes are evaluated in the declared order, and `/`
  # would capture everything. With a slash at the end: NGINX compares strings, and `/api` would take the console of an
  # organization whose name begins like it (`/apiary/…`).
  - path: {{ printf "%s/" (.Values.api.ingress.basePath | trimSuffix "/") | quote }}
    action:
      proxy:
        upstream: api
  # graal-api's MLflow proxy (decision D3): `/mlflow/<tenant>/<project>/**`,
  # graal token required, relayed to the INTERNAL MLflow server (`mlflow` component,
  # never routed here). Same process as the API, hence same upstream.
  - path: "/mlflow/"
    action:
      proxy:
        upstream: api
  # Notification websocket (debt 16): same process as the API. EXACT match,
  # nothing else under /push. The token goes through `Sec-WebSocket-Protocol`, never in the URL:
  # the ingress access log only sees `?tenant=` (PushHandshakeFilter). The silence
  # timeout is that of the upstream (`longPollTimeout`).
  - path: "=/push"
    action:
      proxy:
        upstream: api
{{- if .graalAliasRedirect }}
  # ALIAS (`api.ingress.aliases`): a browser is redirected to the canonical host, same path and same
  # query (`${request_uri}`). The machine paths, above, are still served here.
  - path: "/"
    action:
      redirect:
        url: {{ printf "%s${request_uri}" .graalAliasRedirect | quote }}
        code: 301
{{- else if .Values.console.enabled }}
  - path: "/"
    action:
      pass: console
{{- else }}
  # Without a console, the host only serves the API: this avoids a bare 404 at the root.
  - path: "/"
    action:
      proxy:
        upstream: api
{{- end }}
{{- end -}}

{{/*
Custom domains (F9.11): a safe object name derived from the host, and the TLS Secret of the
domain — the one provided by the installer (`tlsSecretName`), otherwise the one cert-manager writes.
*/}}
{{- define "graal.domainSlug" -}}
{{- . | lower | replace "." "-" | trunc 50 | trimSuffix "-" -}}
{{- end -}}

{{- define "graal.domainTlsSecret" -}}
{{- .domain.tlsSecretName | default (printf "%s-domain-%s-certificate-secret" (include "graal.fullname" .ctx) (include "graal.domainSlug" .domain.host)) -}}
{{- end -}}
