{{- define "dt.labels" -}}
app: dataturntable
app.kubernetes.io/part-of: dataturntable
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end }}

{{/* name of an image from .Values.images */}}
{{- define "dt.image" -}}
{{ .repository }}{{ if .digest }}@{{ .digest }}{{ else }}:{{ .tag }}{{ end }}
{{- end }}

{{- define "dt.pullSecrets" -}}
{{- with .Values.images.pullSecrets }}
imagePullSecrets:
  {{- range . }}
  - name: {{ . }}
  {{- end }}
{{- end }}
{{- end }}

{{/* What every pod has: variables like KAFKA_PORT, which Kubernetes would add, are read by Kafka as settings. */}}
{{- define "dt.pod" -}}
enableServiceLinks: false
{{- include "dt.pullSecrets" . }}
{{- end }}

{{/* list: name, size, component, root[, access mode, storage class]. Volumes outlive `helm uninstall`. */}}
{{- define "dt.volume" -}}
{{- $root := index . 3 -}}
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: {{ index . 0 }}
  labels:
    {{- include "dt.labels" $root | nindent 4 }}
    component: {{ index . 2 }}
  annotations:
    helm.sh/resource-policy: keep
spec:
  accessModes: [{{ if gt (len .) 4 }}{{ index . 4 }}{{ else }}ReadWriteOnce{{ end }}]
  {{- $class := $root.Values.storageClass }}
  {{- if gt (len .) 5 }}{{ $class = default $class (index . 5) }}{{ end }}
  {{- with $class }}
  storageClassName: {{ . }}
  {{- end }}
  resources:
    requests:
      storage: {{ index . 1 }}
{{- end }}

{{/* list: name, port, port name, root */}}
{{- define "dt.service" -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ index . 0 }}
  labels:
    {{- include "dt.labels" (index . 3) | nindent 4 }}
    component: {{ index . 0 }}
spec:
  selector:
    app: dataturntable
    component: {{ index . 0 }}
  ports:
    - name: {{ index . 2 }}
      port: {{ index . 1 }}
      targetPort: {{ index . 1 }}
{{- end }}

{{/* Name under which the platform reaches a component that an operator runs. list: name, target, root */}}
{{- define "dt.alias" -}}
apiVersion: v1
kind: Service
metadata:
  name: {{ index . 0 }}
  labels:
    {{- include "dt.labels" (index . 2) | nindent 4 }}
spec:
  type: ExternalName
  externalName: {{ index . 1 }}.{{ (index . 2).Release.Namespace }}.svc.cluster.local
{{- end }}

{{- define "dt.unprivileged" -}}
allowPrivilegeEscalation: false
capabilities:
  drop: [ALL]
{{- end }}

{{- define "dt.secretEnv" -}}
- name: {{ index . 0 }}
  valueFrom:
    secretKeyRef:
      name: {{ index . 1 }}
      key: {{ index . 2 }}
{{- end }}
