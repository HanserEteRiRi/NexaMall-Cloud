{{- define "common.pod" -}}
{{- $service := .root.Release.Name -}}
{{- $migration := eq .role "migrate" -}}
{{- $server := eq .role "server" -}}
{{- $account := printf "%s-%s" $service (ternary "migrate" "app" $migration) -}}
metadata:
  labels:
    app: {{ ternary $account $service $migration }}
    role: {{ .role }}
  annotations:
    nexamall.local/rollout: {{ .root.Values.rollout | quote }}
spec:
  serviceAccountName: {{ $account }}
  automountServiceAccountToken: false
  enableServiceLinks: false
  restartPolicy: {{ ternary "Always" "Never" $server }}
  securityContext:
    runAsUser: 10001
    runAsGroup: 10001
    fsGroup: 10001
  containers:
    - name: {{ ternary "flyway" $service $migration }}
      image: {{ printf "nexamall/%s:%s" $service .root.Values.revision | quote }}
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
        requests: {cpu: 100m, memory: 192Mi}
        limits: {cpu: "2", memory: 640Mi}
      envFrom:
        - configMapRef:
            name: {{ $service }}
      env:
        - name: JAVA_TOOL_OPTIONS
          value: "-XX:ActiveProcessorCount=2"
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
      {{- else if $server }}
      {{- if ne $service "inventory" }}
      args: ["--{{ $service }}.mode=container"]
      {{- end }}
      ports:
        - name: grpc
          containerPort: {{ .port }}
      startupProbe:
        tcpSocket: {port: {{ .port }}}
        periodSeconds: 2
        failureThreshold: 75
      readinessProbe:
        tcpSocket: {port: {{ .port }}}
        periodSeconds: 3
        failureThreshold: 2
      livenessProbe:
        tcpSocket: {port: {{ .port }}}
        periodSeconds: 10
        failureThreshold: 3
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
