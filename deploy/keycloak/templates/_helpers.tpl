{{/* vim: set filetype=mustache: */}}

{{- define "graalKeycloak.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "graalKeycloak.labels" -}}
app: graal-keycloak
chart: {{ include "graalKeycloak.chart" . }}
release: {{ .Release.Name }}
heritage: {{ .Release.Service }}
env: {{ .Values.environment }}
{{- end -}}


{{/*
Exposure type: `virtualserver` (default) or `ingress` (networking.k8s.io/v1).
*/}}
{{- define "graalKeycloak.ingressKind" -}}
{{- $k := .Values.ingress.kind | default "virtualserver" -}}
{{- if not (has $k (list "virtualserver" "ingress")) -}}
{{- fail (printf "keycloak: ingress.kind is %q — expected `virtualserver` or `ingress`." $k) -}}
{{- end -}}
{{- $k -}}
{{- end -}}
