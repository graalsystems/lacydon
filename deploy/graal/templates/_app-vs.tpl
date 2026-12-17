{{/*
Upstreams et routes de l'hôte applicatif (console + API), partagés par l'hôte de la
plateforme (virtualserver-app.yaml) et par chaque DOMAINE PERSONNALISÉ d'un locataire
(virtualserver-domains.yaml, F9.11, 2026-10-11) : les mêmes routes, au caractère près.
`graalAliasRedirect` (posé par virtualserver-app.yaml pour un ALIAS, `api.ingress.aliases`) : l'URL
de l'hôte canonique ; la route `/` (la console) y renvoie alors en 301, sans upstream de console.
*/}}
{{- define "graal.appVsUpstreamsRoutes" -}}
upstreams:
  - name: api
    service: {{ include "graal.fullname" . }}-api-svc
    port: 80
    buffering: false
    # Téléversement de code, de wheels et de jeux de données : pas de plafond
    # ici, c'est l'application qui décide.
    client-max-body-size: "0"
    # ⚠️ DÉLIBÉRÉMENT PAS DE `next-upstream` SUR LES MÉTHODES NON IDEMPOTENTES,
    # et de toute façon inutile : il n'y a qu'une seule réplique (voir
    # api-deployment.yaml). Rejouer un POST « lancer ce job » créerait deux runs.
    next-upstream: "error timeout"
    next-upstream-tries: 1
    keepalive: 32
    # Le websocket de notifications et le suivi de logs en direct tiennent une
    # connexion ouverte sans octet pendant de longues minutes. Le défaut nginx
    # (60 s) la couperait, et le symptôme côté console serait « les logs
    # s'arrêtent » — pas une erreur.
    read-timeout: {{ .Values.api.ingress.longPollTimeout | quote }}
    send-timeout: {{ .Values.api.ingress.longPollTimeout | quote }}
{{- if and .Values.console.enabled (not .graalAliasRedirect) }}
  - name: console
    service: {{ include "graal.fullname" . }}-console-svc
    port: 80
    keepalive: 32
{{- end }}
{{- if .Values.edge.enabled }}
  # Broker de l'edge (ADR 0085) : MQTT 5 sur WebSocket, web_mqtt en clair derrière ce TLS. Une
  # connexion vit des heures : sans ce plafond, NGINX la couperait au bout de 60 s de silence (le
  # keep-alive MQTT est de 60 s : la marge serait nulle). Pas de tampon : un message MQTT doit
  # partir tout de suite, pas quand un tampon est plein. Jamais de rejeu sur un autre pod.
  - name: edge
    service: {{ include "graal.fullname" . }}-edge-svc
    port: {{ .Values.edge.webMqttPort }}
    buffering: false
    read-timeout: {{ .Values.edge.ingress.readTimeout | quote }}
    send-timeout: {{ .Values.edge.ingress.readTimeout | quote }}
    next-upstream: "error"
    next-upstream-tries: 1
{{- if and .Values.edge.registry.enabled .graalPlatformHost }}
  # Relais d'images des sites (ADR 0099) : des couches jusqu'à ~1 Gio, relayées sans tampon.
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
  # La façade REST Iceberg (ADR 0029) est INTERNE : jamais servie par l'hôte public, même si une
  # route plus bas relaie `/` vers graal-api. graal-api la refuse aussi (X-Real-IP, chemin décodé).
  - path: "/iceberg"
    action:
      return:
        code: 404
        type: text/plain
        body: "Not Found"
  # Les routes INTERNES de graal-api (ADR 0085 : le hook d'authentification du broker,
  # `/internal/edge/broker/*`) : refusées ici sur TOUT hôte qui relaie vers graal-api, console
  # coupée comprise (la route `/` relaie alors vers l'API). Rendue que l'edge soit armé ou non :
  # la route existe dans graal-api dans les deux cas. graal-api la refuse aussi (en-têtes de relais).
  - path: "/internal"
    action:
      return:
        code: 404
        type: text/plain
        body: "Not Found"
{{- if .Values.edge.enabled }}
  # Correspondance EXACTE : le chemin `ws_path` de web_mqtt, et rien d'autre vers le broker.
  - path: "=/mqtt"
    action:
      pass: edge
{{- end }}
{{- if and .Values.edge.enabled .Values.edge.registry.enabled .graalPlatformHost }}
  # Sur l'hôte de la PLATEFORME seulement (`graalPlatformHost`, posé par virtualserver-app.yaml),
  # jamais sur le domaine personnalisé d'un locataire. Le protocole des registres impose `/v2/` à la racine de l'hôte. Le relais n'y sert que des
  # lectures par digest du projet public `graal-runtime` ; tout le reste y répond 404.
  - path: "/v2/"
    action:
      pass: edge-registry
{{- end }}
  # L'API d'abord : les préfixes sont évalués dans l'ordre déclaré, et `/`
  # capturerait tout.
  - path: {{ .Values.api.ingress.basePath | quote }}
    action:
      proxy:
        upstream: api
  # Proxy MLflow de graal-api (décision D3) : `/mlflow/<locataire>/<projet>/**`,
  # jeton graal exigé, relayé au serveur MLflow INTERNE (composant `mlflow`,
  # jamais routé ici). Même processus que l'API, donc même upstream.
  - path: "/mlflow"
    action:
      proxy:
        upstream: api
  # Websocket de notifications (dette 16) : même processus que l'API. Correspondance EXACTE,
  # rien d'autre sous /push. Le jeton passe dans `Sec-WebSocket-Protocol`, jamais dans l'URL :
  # le journal d'accès de l'ingress ne voit que `?tenant=` (PushHandshakeFilter). Le délai de
  # silence est celui de l'upstream (`longPollTimeout`).
  - path: "=/push"
    action:
      proxy:
        upstream: api
{{- if .graalAliasRedirect }}
  # ALIAS (`api.ingress.aliases`) : un navigateur est renvoyé vers l'hôte canonique, même chemin et même
  # requête (`${request_uri}`). Les chemins des machines, plus haut, restent servis ici.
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
  # Sans console, l'hôte ne sert que l'API : on évite un 404 nu à la racine.
  - path: "/"
    action:
      proxy:
        upstream: api
{{- end }}
{{- end -}}

{{/*
Domaines personnalisés (F9.11) : un nom d'objet sûr dérivé de l'hôte, et le Secret TLS du
domaine — celui fourni par l'installateur (`tlsSecretName`), sinon celui qu'écrit cert-manager.
*/}}
{{- define "graal.domainSlug" -}}
{{- . | lower | replace "." "-" | trunc 50 | trimSuffix "-" -}}
{{- end -}}

{{- define "graal.domainTlsSecret" -}}
{{- .domain.tlsSecretName | default (printf "%s-domain-%s-certificate-secret" (include "graal.fullname" .ctx) (include "graal.domainSlug" .domain.host)) -}}
{{- end -}}
