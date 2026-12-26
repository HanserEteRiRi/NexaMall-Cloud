{{- define "pc.metadata" -}}
name: {{ .Values.role }}
namespace: {{ .Release.Namespace }}
labels:
  app.kubernetes.io/name: {{ .Values.role }}
{{- end }}

{{- define "pc.security" -}}
securityContext:
  allowPrivilegeEscalation: false
  readOnlyRootFilesystem: true
  capabilities:
    drop: ["ALL"]
{{- end }}

{{/* Check all local listeners, including the loopback-only inbox in its own container.
     No credentials and no dependency calls in the probe. */}}
{{- define "pc.probes" -}}
{{- range $name, $period := dict "startupProbe" 3 "readinessProbe" 5 "livenessProbe" 15 }}
{{ $name }}:
  exec:
    command:
      - /bin/bash
      - -ec
      - {{ printf "for port in %s; do : >/dev/tcp/127.0.0.1/$port; done" (join " " $) | quote }}
  timeoutSeconds: 2
  periodSeconds: {{ $period }}
  failureThreshold: {{ ternary 60 3 (eq $name "startupProbe") }}
{{- end }}
{{- end }}
