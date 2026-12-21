{{- define "common.pod" -}}
{{- $service := .root.Release.Name -}}
{{- $migration := eq .role "migrate" -}}
{{- $server := eq .role "server" -}}
{{- $api := eq .role "api" -}}
{{- $runtime := or $api (eq .role "worker") -}}
{{- $metrics := and (or $runtime $server) .root.Values.metrics.enabled -}}
{{- $account := printf "%s-%s" $service (ternary "migrate" "app" $migration) -}}
{{- if $runtime -}}
{{- $account = printf "%s-%s" $service .role -}}
{{- end -}}
{{- $ref := .root.Values.deliveryRef -}}
{{- if and $ref (not (regexMatch (printf "^127[.]0[.]0[.]1:[1-9][0-9]{3,4}/nm/%s@sha256:[a-f0-9]{64}$" $service) $ref)) }}
{{- fail "Invalid delivery reference" }}
{{- end }}
metadata:
  labels:
    app: {{ ternary $account $service $migration }}
    role: {{ default .role .podRole }}
  annotations:
    nexamall.local/rollout: {{ .root.Values.rollout | quote }}
spec:
  {{- if and $ref .root.Values.deliveryNode }}
  {{- if and $server (eq $service "inventory") }}
  affinity:
    nodeAffinity:
      requiredDuringSchedulingIgnoredDuringExecution:
        nodeSelectorTerms:
          - matchExpressions:
              - key: kubernetes.io/hostname
                operator: In
                values: ["{{ .root.Values.deliveryNode }}2", "{{ .root.Values.deliveryNode }}3"]
    podAntiAffinity:
      preferredDuringSchedulingIgnoredDuringExecution:
        - weight: 100
          podAffinityTerm:
            topologyKey: kubernetes.io/hostname
            labelSelector:
              matchLabels: {app: inventory, role: server}
  tolerations:
    - {key: node.kubernetes.io/unreachable, operator: Exists, effect: NoExecute, tolerationSeconds: 20}
    - {key: node.kubernetes.io/not-ready, operator: Exists, effect: NoExecute, tolerationSeconds: 20}
  {{- else }}
  nodeSelector:
    kubernetes.io/hostname: {{ .root.Values.deliveryNode | quote }}
  {{- end }}
  {{- end }}
  serviceAccountName: {{ $account }}
  automountServiceAccountToken: false
  enableServiceLinks: false
  restartPolicy: {{ ternary "Always" "Never" (or $server $runtime) }}
  {{- if $runtime }}
  terminationGracePeriodSeconds: {{ .config.graceSeconds }}
  {{- end }}
  securityContext:
    runAsUser: 10001
    runAsGroup: 10001
    fsGroup: 10001
  containers:
    - name: {{ ternary "flyway" $service $migration }}
      image: {{ default (printf "nexamall/%s:%s" $service .root.Values.revision) $ref | quote }}
      imagePullPolicy: Never
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        runAsNonRoot: true
        capabilities:
          drop: ["ALL"]
        seccompProfile:
          type: RuntimeDefault
      resources:
        {{- if $runtime }}
        {{- toYaml .config.resources | nindent 8 }}
        {{- else }}
        requests: {cpu: 100m, memory: 192Mi}
        limits: {cpu: "2", memory: 640Mi}
        {{- end }}
      envFrom:
        - configMapRef:
            name: {{ $service }}
      env:
        {{- if $runtime }}
        - name: HOSTNAME
          valueFrom:
            fieldRef: {fieldPath: metadata.name}
        {{- end }}
        - name: JAVA_TOOL_OPTIONS
          value: "-XX:ActiveProcessorCount=2{{ if and $runtime (eq $service "trade") }} -Dsun.net.inetaddr.ttl=3{{ end }}"
        - name: {{ ternary "DB_USER" "SPRING_DATASOURCE_USERNAME" $migration }}
          valueFrom:
            secretKeyRef: {name: {{ $account }}, key: username}
        - name: {{ ternary "DB_PASSWORD" "SPRING_DATASOURCE_PASSWORD" $migration }}
          valueFrom:
            secretKeyRef: {name: {{ $account }}, key: password}
      volumeMounts:
        - name: tmp
          mountPath: /tmp
      {{- if $migration }}
        - name: runner
          mountPath: /runner
          readOnly: true
      command: ["java", "-cp", "/runner:/app.jar:/app/lib/*", "Migrate", "{{ $service }}"]
      {{- else if or $server $runtime }}
      {{- if or $runtime $metrics (ne $service "inventory") }}
      args:
        {{- if $metrics }}
        {{- if .root.Values.tracing.enabled }}
        - "--nm.tracing.enabled=true"
        {{- end }}
        - "--nm.metrics.enabled=true"
        - "--nm.metrics.mode=container"
        - "--nm.service={{ $service }}"
        - "--nm.role={{ default .role .podRole }}"
        {{- end }}
        {{- if $server }}
        {{- if ne $service "inventory" }}
        - "--{{ $service }}.mode=container"
        {{- end }}
        {{- else }}
        - "--{{ $service }}.role={{ .role }}"
        - "--{{ $service }}.{{ .role }}.mode=container"
        - "--{{ $service }}.{{ .role }}.port={{ .port }}"
        - "--spring.datasource.hikari.maximum-pool-size={{ .config.poolSize }}"
        - "--spring.datasource.hikari.minimum-idle=1"
        {{- if eq $service "trade" }}
        - "--trade.inventory.mode={{ .root.Values.inventoryMode }}"
        - "--trade.{{ .role }}.parallelism={{ .config.parallelism }}"
        {{- if $api }}
        - "--trade.probe=true"
        {{- if .config.reportInstance }}
        - "--trade.api.report-instance=true"
        {{- end }}
        {{- else }}
        {{- if .root.Values.deliveryRef }}
        - "--trade.worker.review-seconds=5"
        {{- end }}
        - {{ printf "--trade.worker.tasks=%s" .config.tasks | quote }}
        {{- end }}
        {{- end }}
        {{- if not $api }}
        - "--{{ $service }}.worker.lease-seconds={{ .config.leaseSeconds }}"
        {{- if .config.pause }}
        - {{ printf "--%s.pause=%s" $service .config.pause | quote }}
        {{- end }}
        {{- end }}
        {{- end }}
      {{- end }}
      ports:
        - name: {{ ternary "http" "grpc" $runtime }}
          containerPort: {{ .port }}
        {{- if $metrics }}
        - name: metrics
          containerPort: 9464
        {{- end }}
      {{- if $runtime }}
      startupProbe:
        httpGet: {path: {{ ternary "/ready" "/health" $api }}, port: http}
        periodSeconds: 2
        failureThreshold: 75
      readinessProbe:
        httpGet: {path: {{ ternary "/ready" "/health" $api }}, port: http}
        periodSeconds: 3
        failureThreshold: 2
      livenessProbe:
        httpGet: {path: {{ ternary "/live" "/health" $api }}, port: http}
        periodSeconds: 10
        failureThreshold: 3
      {{- else }}
      startupProbe:
        tcpSocket: {port: {{ .port }}}
        periodSeconds: 2
        failureThreshold: 75
      readinessProbe:
        tcpSocket: {port: {{ if and .root.Values.deliveryRef .root.Values.deliveryUnready (eq $service "payment") }}1{{ else }}{{ .port }}{{ end }}}
        periodSeconds: 3
        failureThreshold: 2
      livenessProbe:
        tcpSocket: {port: {{ .port }}}
        periodSeconds: 10
        failureThreshold: 3
      {{- end }}
      {{- end }}
  volumes:
    - name: tmp
      emptyDir:
        sizeLimit: 128Mi
    {{- if $migration }}
    - name: runner
      configMap:
        name: flyway-runner
    {{- end }}
{{- end }}
