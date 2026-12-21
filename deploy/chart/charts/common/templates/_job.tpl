{{- define "common.job" -}}
apiVersion: batch/v1
kind: Job
metadata:
  namespace: {{ .root.Release.Namespace }}
  {{- if eq .role "migrate" }}
  name: {{ .root.Release.Name }}-migrate
  annotations:
    helm.sh/hook: pre-install,pre-upgrade
    helm.sh/hook-delete-policy: before-hook-creation
  {{- else }}
  generateName: {{ .root.Release.Name }}-
  {{- end }}
spec:
  backoffLimit: 0
  activeDeadlineSeconds: 150
  template:
    {{- include "common.pod" . | nindent 4 }}
{{- end }}
