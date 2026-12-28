import ComponentTabs from '../components/ComponentTabs';
import RejectedRecords from '../components/RejectedRecords';
import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../stores/auth';
import api, { type ApiError } from '../services/api';
import { hasSecret, withSecretRefs } from '../lib/secrets';
import type {
  Connector,
  BrokerCredential,
  ConnectorImpactSummary,
  ConnectorInboxItem,
  ConnectorReferenceSummary,
  ConnectorStatus,
  StatusCheck,
} from '../types';

const connectorTypes = ['MQTT', 'REST', 'WEBSOCKET', 'UDP', 'FILE', 'FTP', 'SFTP', 'EMAIL', 'S3', 'ICEBERG', 'JDBC', 'CUSTOM'] as const;
const directions = ['INPUT', 'OUTPUT'] as const;
/**
 * Defines the type `ConnectorType`, the contract implemented by this source unit.
 */
type ConnectorType = typeof connectorTypes[number];

/** Pull connectors polled as inboxes: the platform reads items and acknowledges them at the source. */
const inboxTypes = ['FILE', 'FTP', 'SFTP', 'EMAIL'] as const;
/** Third-party lakehouses: read like an inbox, written in batches. */
const lakehouseTypes = ['S3', 'ICEBERG', 'JDBC'] as const;
const pollingTypes = ['REST', ...inboxTypes, ...lakehouseTypes] as const;
const typeLabels: Partial<Record<ConnectorType, string>> = {
  S3: 'S3 storage (Parquet, CSV, JSON)',
  ICEBERG: 'Iceberg table (REST catalog)',
  JDBC: 'SQL table (Trino, PostgreSQL, Databricks, …)',
};

const isInbox = (type: ConnectorType) => (inboxTypes as readonly string[]).includes(type);
const isLakehouse = (type: ConnectorType) => (lakehouseTypes as readonly string[]).includes(type);
const supportsPolling = (type: ConnectorType) => (pollingTypes as readonly string[]).includes(type);

/**
 * Defines the type `ConnectorConfigField`, the contract implemented by this source unit.
 */
type ConnectorConfigField = {
  key: string;
  label: string;
  type?: 'text' | 'url' | 'number' | 'password' | 'select' | 'textarea';
  placeholder?: string;
  required?: boolean;
  hint?: string;
  /** Fixed choices for `select`; the first entry is the platform default. */
  options?: readonly string[];
  /** The value is stored as a secret and the connector keeps only a reference. */
  sensitive?: boolean;
  /** The field only applies to connectors of this direction. */
  only?: 'INPUT' | 'OUTPUT';
};

const afterReadOptions = ['move', 'delete', 'keep'] as const;
const formatOptions = ['auto', 'csv', 'json', 'jsonl', 'text', 'binary'] as const;

/** Fields shared by the file-like inboxes: which items are read and what happens afterwards. */
const inboxItemFields: ConnectorConfigField[] = [
  { key: 'pattern', label: 'File Name Pattern', placeholder: '*.csv', hint: 'Glob on the item name. Empty reads every file.' },
  { key: 'format', label: 'Format', type: 'select', options: formatOptions, hint: 'auto decides by file extension and content. CSV and JSON lines become records.' },
];

const s3KeyFields: ConnectorConfigField[] = [
  { key: 'accessKeyId', label: 'Access Key ID' },
  { key: 'secretAccessKey', label: 'Secret Access Key', type: 'password', sensitive: true },
  { key: 'pathStyle', label: 'Path-Style Addresses', type: 'select', options: ['true', 'false'], hint: 'Default: on when an endpoint is set, off for AWS.' },
];

/** Lakehouse targets are written in batches: one write per record would leave countless tiny files. */
const batchFields: ConnectorConfigField[] = [
  { key: 'flushSeconds', label: 'Write Every (s)', type: 'number', only: 'OUTPUT', placeholder: '60', hint: 'Records are collected and written together, so they appear in the target after at most about this time.' },
  { key: 'maxBatchRecords', label: 'Write at Records', type: 'number', only: 'OUTPUT', placeholder: '10000', hint: 'Writes earlier when this many records are waiting.' },
];

const fieldsFor = (type: ConnectorType, direction: string) =>
  (connectorConfigSchema[type] || []).filter((field) => !field.only || field.only === direction);

const connectorConfigSchema: Record<ConnectorType, ConnectorConfigField[]> = {
  MQTT: [
    {
      key: 'broker', label: 'Broker URL', type: 'url', required: true,
      placeholder: 'mqtt://broker:1883  or  mqtts://broker:8883',
      hint: 'Use mqtt:// for plain TCP (port 1883) or mqtts:// for TLS (port 8883). Port 8883 is auto-upgraded to TLS.',
    },
    { key: 'clientId', label: 'Client ID', placeholder: 'dt-edge-ingest' },
    { key: 'username', label: 'Username' },
    { key: 'password', label: 'Password', type: 'password', sensitive: true },
  ],
  REST: [
    { key: 'baseUrl', label: 'Base URL', type: 'url', required: true, placeholder: 'https://api.example.com' },
    { key: 'path', label: 'Path', placeholder: '/ingest' },
    { key: 'method', label: 'Method', placeholder: 'POST' },
    { key: 'authToken', label: 'Auth Token', type: 'password', sensitive: true },
  ],
  WEBSOCKET: [
    { key: 'url', label: 'WebSocket URL', type: 'url', required: true, placeholder: 'wss://stream.example.com/events' },
    { key: 'path', label: 'Path', placeholder: '/socket' },
    { key: 'authToken', label: 'Auth Token', type: 'password', sensitive: true },
  ],
  UDP: [
    { key: 'host', label: 'Host', required: true, placeholder: 'udp-gateway.internal' },
    { key: 'port', label: 'Port', type: 'number', required: true, placeholder: '5140' },
  ],
  FILE: [
    {
      key: 'path', label: 'Directory', required: true, placeholder: 'inbox',
      hint: 'Directory below the file connector base directory. Point it at a subfolder of that directory, not at a single file.',
    },
    ...inboxItemFields,
    { key: 'afterRead', label: 'After Read', type: 'select', options: afterReadOptions, hint: 'move files into .processed, delete them, or keep them.' },
    { key: 'minAgeSeconds', label: 'Minimum Age (s)', type: 'number', placeholder: '10', hint: 'Skip files modified less than this ago, so half-written files are not read.' },
  ],
  FTP: [
    { key: 'host', label: 'Host', required: true, placeholder: 'ftp.example.com' },
    { key: 'port', label: 'Port', type: 'number', placeholder: '21' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['explicit', 'implicit', 'none'], hint: 'FTPS verifies the server certificate against the JVM truststore.' },
    { key: 'username', label: 'Username', required: true, placeholder: 'anonymous' },
    { key: 'password', label: 'Password', type: 'password', sensitive: true },
    { key: 'path', label: 'Remote Directory', required: true, placeholder: '/upload' },
    ...inboxItemFields,
    { key: 'afterRead', label: 'After Read', type: 'select', options: afterReadOptions },
    { key: 'minAgeSeconds', label: 'Minimum Age (s)', type: 'number', placeholder: '10' },
  ],
  SFTP: [
    { key: 'host', label: 'Host', required: true, placeholder: 'sftp.example.com' },
    { key: 'port', label: 'Port', type: 'number', placeholder: '22' },
    { key: 'username', label: 'Username', required: true },
    { key: 'password', label: 'Password', type: 'password', sensitive: true },
    {
      key: 'privateKey', label: 'Private Key', type: 'textarea', sensitive: true,
      placeholder: '-----BEGIN OPENSSH PRIVATE KEY-----',
      hint: 'OpenSSH or PEM key text. Leave key and password empty to authenticate with neither.',
    },
    { key: 'passphrase', label: 'Key Passphrase', type: 'password', sensitive: true },
    {
      key: 'hostKeyFingerprint', label: 'Host Key Fingerprint', placeholder: 'SHA256:base64…',
      hint: 'Required. The server key is trusted only when it matches; the first connection reports the fingerprint the server presented.',
    },
    { key: 'path', label: 'Remote Directory', required: true, placeholder: '/upload' },
    ...inboxItemFields,
    { key: 'afterRead', label: 'After Read', type: 'select', options: afterReadOptions },
    { key: 'minAgeSeconds', label: 'Minimum Age (s)', type: 'number', placeholder: '10' },
  ],
  EMAIL: [
    { key: 'host', label: 'IMAP Host', required: true, placeholder: 'imap.example.com' },
    { key: 'port', label: 'Port', type: 'number', placeholder: '993' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['implicit', 'starttls', 'none'], hint: 'implicit = port 993, starttls = port 143.' },
    { key: 'username', label: 'Username', required: true },
    { key: 'password', label: 'Password', type: 'password', sensitive: true },
    { key: 'folder', label: 'Folder', placeholder: 'INBOX' },
    {
      key: 'content', label: 'Read', type: 'select', options: ['attachments', 'body'],
      hint: 'attachments parses every attachment (filtered by the pattern); body takes the plain text part.',
    },
    { key: 'pattern', label: 'Attachment Pattern', placeholder: '*.csv' },
    { key: 'afterRead', label: 'After Read', type: 'select', options: ['seen', 'move', 'delete', 'keep'], hint: 'Messages are read with PEEK; only this step changes the mailbox.' },
  ],
  S3: [
    { key: 'endpoint', label: 'Endpoint', type: 'url', placeholder: 'https://s3.example.com', hint: 'Leave empty for AWS. Any storage with the S3 API works, e.g. SeaweedFS, Ceph, Cloudflare R2 or Google Cloud Storage with HMAC keys.' },
    { key: 'region', label: 'Region', placeholder: 'us-east-1' },
    { key: 'bucket', label: 'Bucket', required: true },
    { key: 'prefix', label: 'Folder', placeholder: 'raw/readings', hint: 'Objects are read or written below this prefix.' },
    ...s3KeyFields,
    { key: 'format', label: 'Format', type: 'select', options: ['parquet', 'jsonl', 'csv'] },
    { key: 'timestampField', label: 'Timestamp Field', only: 'OUTPUT', placeholder: 'time', hint: 'Record field stored as a timestamp in Parquet. Numbers are stored as double, nested values as JSON text.' },
    { key: 'partitionByDay', label: 'Folder per Day', type: 'select', options: ['true', 'false'], only: 'OUTPUT', hint: 'Writes into date=YYYY-MM-DD folders.' },
    ...batchFields,
    { key: 'pattern', label: 'File Name Pattern', only: 'INPUT', placeholder: '*.parquet' },
    { key: 'afterRead', label: 'After Read', type: 'select', options: ['keep', 'move', 'delete'], only: 'INPUT', hint: 'keep leaves the object; it is read again only when its content changes.' },
    { key: 'minAgeSeconds', label: 'Minimum Age (s)', type: 'number', only: 'INPUT', placeholder: '10' },
  ],
  ICEBERG: [
    { key: 'catalogUri', label: 'Catalog URL', type: 'url', required: true, placeholder: 'https://catalog.example.com/api/catalog', hint: 'An Iceberg REST catalog, e.g. Polaris, Lakekeeper, Nessie, Unity Catalog or AWS Glue.' },
    { key: 'warehouse', label: 'Warehouse', placeholder: 'analytics' },
    { key: 'table', label: 'Table', required: true, placeholder: 'plant.readings' },
    { key: 'auth', label: 'Catalog Sign-in', type: 'select', options: ['none', 'oauth2', 'token', 'sigv4'], hint: 'oauth2 uses client ID and secret, token a bearer token, sigv4 signs with the access key below (AWS).' },
    { key: 'clientId', label: 'Client ID' },
    { key: 'clientSecret', label: 'Client Secret', type: 'password', sensitive: true },
    { key: 'oauthServerUri', label: 'OAuth Token URL', type: 'url' },
    { key: 'scope', label: 'OAuth Scope', placeholder: 'PRINCIPAL_ROLE:ALL' },
    { key: 'token', label: 'Bearer Token', type: 'password', sensitive: true },
    { key: 's3Endpoint', label: 'Storage Endpoint', type: 'url', placeholder: 'https://s3.example.com', hint: 'S3 endpoint of the table files. Leave empty when the catalog supplies it, or for AWS.' },
    { key: 'region', label: 'Region', placeholder: 'us-east-1' },
    ...s3KeyFields.map((field) => ({ ...field, hint: field.key === 'accessKeyId' ? 'Leave empty when the catalog hands out storage credentials.' : field.hint })),
    { key: 'tableMode', label: 'Table Changes', type: 'select', options: ['existing', 'manage'], only: 'OUTPUT', hint: 'existing never changes the table and rejects unknown fields. manage creates the table and adds columns for new fields.' },
    { key: 'timestampField', label: 'Timestamp Field', only: 'OUTPUT', placeholder: 'time', hint: 'Used when the table is created: stored as a timestamp and partitioned by day.' },
    ...batchFields,
    { key: 'since', label: 'Read From', only: 'INPUT', placeholder: '2026-01-01T00:00:00Z', hint: 'Reads data appended after this time. Empty: from the creation of this connector.' },
  ],
  JDBC: [
    { key: 'engine', label: 'Engine', type: 'select', required: true, options: ['trino', 'postgresql', 'databricks', 'snowflake', 'arrow-flight-sql'], hint: 'Trino and PostgreSQL work at once. For the others an administrator installs the JDBC driver; arrow-flight-sql is Dremio.' },
    { key: 'host', label: 'Host', required: true, placeholder: 'trino.example.com' },
    { key: 'port', label: 'Port', type: 'number' },
    { key: 'database', label: 'Database', placeholder: 'catalog/schema', hint: 'Trino: catalog/schema.' },
    { key: 'table', label: 'Table', required: true, placeholder: 'schema.readings', hint: 'The table must exist.' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['true', 'false'] },
    { key: 'username', label: 'Username' },
    { key: 'password', label: 'Password or Token', type: 'password', sensitive: true },
    { key: 'httpPath', label: 'HTTP Path (Databricks)' },
    { key: 'warehouse', label: 'Warehouse (Snowflake)' },
    { key: 'cursorColumn', label: 'Growing Column', only: 'INPUT', required: true, placeholder: 'id', hint: 'A column that only grows, e.g. a serial number or an insert time. Each poll reads the rows after the last value.' },
    { key: 'startAt', label: 'Start After', only: 'INPUT', hint: 'First value to skip. Empty reads the table from the beginning.' },
    { key: 'lagSeconds', label: 'Wait for Late Rows (s)', type: 'number', only: 'INPUT', hint: 'Only for a timestamp column: rows younger than this are read later.' },
    { key: 'batchColumn', label: 'Batch Column', only: 'OUTPUT', hint: 'Optional text column for a write id. Without it, a connection lost at the wrong moment can insert a batch twice.' },
    ...batchFields,
  ],
  CUSTOM: [
    { key: 'handler', label: 'Handler ID', placeholder: 'custom.transform.v1' },
    { key: 'endpoint', label: 'Endpoint', placeholder: 'plugin://transformers/default' },
  ],
};

/**
 * Initializes, connects, or acquires the named runtime resource.
 */
const initialConfigByType = (type: ConnectorType, existing?: Record<string, unknown>) => {
  const fields = connectorConfigSchema[type] || [];
  return fields.reduce<Record<string, string>>((acc, field) => {
    if (field.sensitive) {
      // Never pre-fill credential fields — the backend stores them as secrets and never
      // returns them. Leave blank: an empty value keeps the secret that is already stored.
      acc[field.key] = '';
    } else {
      const value = existing?.[field.key];
      acc[field.key] = value == null ? '' : String(value);
    }
    return acc;
  }, {});
};

/** Config fields whose values must be stored as secrets. */
const sensitiveKeysOf = (type: ConnectorType) =>
  (connectorConfigSchema[type] || []).filter((field) => field.sensitive).map((field) => field.key);

export default function Connectors() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { user, selectedTenantId, tenantContexts } = useAuthStore();
  const abilities = user?.abilities || [];
  /**
   * Evaluates the named capability or state predicate.
   */
  const hasAbility = (ability: string) => Boolean(user?.superadmin || abilities.includes('*') || abilities.includes(ability));
  const canManageTenant = hasAbility('tenant:manage');
  const canReadConnectors = canManageTenant || hasAbility('connector:read') || hasAbility('connector:write') || hasAbility('connector:delete');
  const canWriteConnectors = canManageTenant || hasAbility('connector:write');
  const canDeleteConnectors = canManageTenant || hasAbility('connector:delete');
  const canManageBrokerUsers = canManageTenant;
  const canReadBrokerUsers = canReadConnectors;
  const [connectors, setConnectors] = useState<Connector[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [showModal, setShowModal] = useState(false);
  const [editingConnector, setEditingConnector] = useState<Connector | null>(null);
  const [savingConnector, setSavingConnector] = useState(false);
  const [deletingId, setDeletingId] = useState<string | null>(null);
  const [togglingId, setTogglingId] = useState<string | null>(null);
  const [testingId, setTestingId] = useState<string | null>(null);
  const [cloningId, setCloningId] = useState<string | null>(null);
  const [cloneSource, setCloneSource] = useState<Connector | null>(null);
  const [showCloneModal, setShowCloneModal] = useState(false);
  const [cloneForm, setCloneForm] = useState({
    name: '',
    direction: 'INPUT' as Connector['direction'],
    description: '',
    keepSecrets: false,
  });
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);
  const [filterType, setFilterType] = useState<string>('ALL');
  const [filterDirection, setFilterDirection] = useState<string>('ALL');
  const [filterActive, setFilterActive] = useState<'ALL' | 'ACTIVE' | 'INACTIVE'>('ALL');
  const [filterQuery, setFilterQuery] = useState('');
  const [toast, setToast] = useState<{ message: string; type: 'success' | 'error' } | null>(null);
  const [formData, setFormData] = useState({
    name: '',
    connectorType: 'MQTT' as ConnectorType,
    direction: 'INPUT' as Connector['direction'],
    config: initialConfigByType('MQTT'),
    description: '',
    pollingEnabled: false,
    pollingIntervalSeconds: 60,
  });
  const [mqttDefaults, setMqttDefaults] = useState<{
    internalBrokerUrl: string;
    externalBrokerUrl: string;
    websocketUrl: string;
    defaultTopic: string;
    integratedBrokerLabel: string;
  } | null>(null);
  const [brokerCredentials, setBrokerCredentials] = useState<BrokerCredential[]>([]);
  const [showBrokerModal, setShowBrokerModal] = useState(false);
  const [editingBrokerCredential, setEditingBrokerCredential] = useState<BrokerCredential | null>(null);
  const [savingBrokerCredential, setSavingBrokerCredential] = useState(false);
  const [deletingBrokerCredentialId, setDeletingBrokerCredentialId] = useState<string | null>(null);
  const [rotatingBrokerCredentialId, setRotatingBrokerCredentialId] = useState<string | null>(null);
  const [revealedBrokerPassword, setRevealedBrokerPassword] = useState<string>('');
  const [usageModal, setUsageModal] = useState<ConnectorReferenceSummary | null>(null);
  const [loadingUsageId, setLoadingUsageId] = useState<string | null>(null);
  const [impactModal, setImpactModal] = useState<ConnectorImpactSummary | null>(null);
  const [loadingImpactId, setLoadingImpactId] = useState<string | null>(null);
  const [impactWindowHours, setImpactWindowHours] = useState<1 | 24 | 168>(24);
  const [impactActiveOnly, setImpactActiveOnly] = useState(false);
  const [impactRiskAtLeast, setImpactRiskAtLeast] = useState<'LOW' | 'MEDIUM' | 'HIGH'>('LOW');
  const [connectorStatuses, setConnectorStatuses] = useState<Record<string, ConnectorStatus>>({});
  const [modalStatus, setModalStatus] = useState<ConnectorStatus | null>(null);
  const [loadingModalStatus, setLoadingModalStatus] = useState(false);
  const [disconnectImpactModal, setDisconnectImpactModal] = useState<ConnectorImpactSummary | null>(null);
  const [pendingDisconnectConnector, setPendingDisconnectConnector] = useState<Connector | null>(null);
  const [rejectedConnector, setRejectedConnector] = useState<Connector | null>(null);
  const [inboxModal, setInboxModal] = useState<Connector | null>(null);
  const [inboxItems, setInboxItems] = useState<ConnectorInboxItem[]>([]);
  const [loadingInbox, setLoadingInbox] = useState(false);
  const [retryingInboxItemId, setRetryingInboxItemId] = useState<string | null>(null);
  const [brokerForm, setBrokerForm] = useState({
    name: '',
    username: '',
    password: '',
    allowedTopicsText: 'dataturntable/events/#',
    isActive: true,
  });

  const tenantId = selectedTenantId || user?.tenantId || tenantContexts[0]?.tenantId;

  /**
   * Implements `showToast` for this source unit.
   */
  const showToast = (message: string, type: 'success' | 'error') => {
    setToast({ message, type });
    setTimeout(() => setToast(null), 3500);
  };

  // ── Status helpers ─────────────────────────────────────────────────────────

  const aggregateStatus = (status?: ConnectorStatus): 'OK' | 'WARN' | 'ERROR' | 'UNKNOWN' => {
    if (!status || status.checks.length === 0) return 'UNKNOWN';
    if (status.checks.some((c: StatusCheck) => c.status === 'ERROR')) return 'ERROR';
    if (status.checks.some((c: StatusCheck) => c.status === 'WARN')) return 'WARN';
    if (status.checks.every((c: StatusCheck) => c.status === 'OK')) return 'OK';
    return 'UNKNOWN';
  };

  /**
   * Implements `statusDot` for this source unit.
   */
  const statusDot = (agg: 'OK' | 'WARN' | 'ERROR' | 'UNKNOWN') => {
    const colors = { OK: 'bg-green-500', WARN: 'bg-amber-400', ERROR: 'bg-red-500', UNKNOWN: 'bg-gray-300' };
    const titles = { OK: 'Healthy', WARN: 'Warning', ERROR: 'Error', UNKNOWN: 'Status unknown' };
    return (
      <span
        className={`inline-block w-2.5 h-2.5 rounded-full ${colors[agg]} shrink-0`}
        title={titles[agg]}
      />
    );
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadStatuses = async (tid: string) => {
    try {
      const data = await api.getConnectorStatuses(tid);
      setConnectorStatuses(data);
    } catch {
      // status is best-effort; don't show errors to the user
    }
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadModalStatus = async (connectorId: string) => {
    setLoadingModalStatus(true);
    try {
      const data = await api.getConnectorStatus(connectorId);
      setModalStatus(data);
    } catch {
      setModalStatus(null);
    } finally {
      setLoadingModalStatus(false);
    }
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadConnectors = async (tid: string) => {
    const type = filterType === 'ALL' ? undefined : filterType;
    const direction = filterDirection === 'ALL' ? undefined : filterDirection;
    const isActive = filterActive === 'ALL' ? undefined : filterActive === 'ACTIVE';
    const data = await api.getConnectors(tid, type, direction, {
      query: filterQuery,
      isActive,
    });
    setConnectors(data);
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const loadBrokerCredentials = async (tid: string) => {
    if (!canReadBrokerUsers) {
      setBrokerCredentials([]);
      return;
    }
    const data = await api.getMqttBrokerCredentials(tid);
    setBrokerCredentials(data);
  };

  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    /**
     * Implements `fetchConnectors` for this source unit.
     */
    const fetchConnectors = async () => {
      if (!tenantId) {
        setLoading(false);
        return;
      }
      if (!canReadConnectors) {
        setConnectors([]);
        setError('');
        setLoading(false);
        return;
      }

      try {
        await loadConnectors(tenantId);
        const defaults = await api.getMqttConnectorDefaults().catch(() => null);
        setMqttDefaults(defaults);
        await loadBrokerCredentials(tenantId);
        await loadStatuses(tenantId);
        setError('');
      } catch (err) {
        console.error('Error fetching connectors:', err);
        setError('Failed to load connectors');
      } finally {
        setLoading(false);
      }
    };

    fetchConnectors();
  }, [tenantId, filterType, filterDirection, filterActive, filterQuery, canReadConnectors, canManageBrokerUsers, canReadBrokerUsers]);

  // Periodically refresh connector statuses (every 15s)
  /**
   * Implements `useEffect` for this source unit.
   */
  useEffect(() => {
    if (!tenantId || !canReadConnectors) return;
    const interval = setInterval(() => loadStatuses(tenantId), 15000);
    return () => clearInterval(interval);
  }, [tenantId, canReadConnectors]);

  /**
   * Implements `openCreateBrokerCredential` for this source unit.
   */
  const openCreateBrokerCredential = () => {
    setEditingBrokerCredential(null);
    setBrokerForm({
      name: '',
      username: '',
      password: '',
      allowedTopicsText: mqttDefaults?.defaultTopic ? `${mqttDefaults.defaultTopic}/#` : 'dataturntable/events/#',
      isActive: true,
    });
    setShowBrokerModal(true);
  };

  /**
   * Implements `openEditBrokerCredential` for this source unit.
   */
  const openEditBrokerCredential = (credential: BrokerCredential) => {
    setEditingBrokerCredential(credential);
    setBrokerForm({
      name: credential.name,
      username: credential.username,
      password: '',
      allowedTopicsText: credential.allowedTopics.join('\n'),
      isActive: credential.isActive,
    });
    setShowBrokerModal(true);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleSaveBrokerCredential = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!tenantId || !canManageBrokerUsers) return;
    const allowedTopics = brokerForm.allowedTopicsText
      .split(/\n|,/)
      .map((topic) => topic.trim())
      .filter(Boolean);
    if (allowedTopics.length === 0) {
      setError('At least one allowed topic is required for MQTT broker credentials');
      return;
    }

    setSavingBrokerCredential(true);
    try {
      if (editingBrokerCredential) {
        await api.updateMqttBrokerCredential(editingBrokerCredential.id, {
          name: brokerForm.name,
          allowedTopics,
          isActive: brokerForm.isActive,
        });
        if (brokerForm.password.trim()) {
          const rotated = await api.rotateMqttBrokerCredentialPassword(editingBrokerCredential.id, brokerForm.password.trim());
          setRevealedBrokerPassword(rotated.password || '');
        }
      } else {
        const created = await api.createMqttBrokerCredential(tenantId, {
          name: brokerForm.name,
          username: brokerForm.username.trim() || undefined,
          password: brokerForm.password.trim() || undefined,
          allowedTopics,
          isActive: brokerForm.isActive,
        });
        setRevealedBrokerPassword(created.password || '');
      }

      await loadBrokerCredentials(tenantId);
      await loadConnectors(tenantId);
      setShowBrokerModal(false);
      setEditingBrokerCredential(null);
      showToast(editingBrokerCredential ? 'Broker credential updated' : 'Broker credential created', 'success');
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to save broker credential');
    } finally {
      setSavingBrokerCredential(false);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleDeleteBrokerCredential = async (id: string) => {
    if (!tenantId) return;
    const activeReferences = brokerCredentials.find((credential) => credential.id === id)?.referenceCount || 0;
    if (activeReferences > 0) {
      setError('Cannot delete this broker credential while MQTT connectors still reference it');
      return;
    }
    setDeletingBrokerCredentialId(id);
    try {
      await api.deleteMqttBrokerCredential(id);
      await loadBrokerCredentials(tenantId);
      await loadConnectors(tenantId);
      showToast('Broker credential deleted', 'success');
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to delete broker credential');
    } finally {
      setDeletingBrokerCredentialId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleRotateBrokerCredentialPassword = async (credential: BrokerCredential) => {
    setRotatingBrokerCredentialId(credential.id);
    try {
      const rotated = await api.rotateMqttBrokerCredentialPassword(credential.id);
      setRevealedBrokerPassword(rotated.password || '');
      if (tenantId) await loadBrokerCredentials(tenantId);
      showToast('Broker credential password rotated', 'success');
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to rotate broker credential password');
    } finally {
      setRotatingBrokerCredentialId(null);
    }
  };

  /**
   * Implements `applyMqttPreset` for this source unit.
   */
  const applyMqttPreset = (mode: 'internal' | 'external') => {
    const broker = mode === 'internal'
      ? (mqttDefaults?.internalBrokerUrl || 'mqtt://mosquitto:1883')
      : (mqttDefaults?.externalBrokerUrl || 'mqtt://localhost:1883');
    setFormData((prev) => ({
      ...prev,
      config: {
        ...prev.config,
        broker,
      },
    }));
  };

  const buildConnectorConfig = (): Record<string, unknown> => {
    const hidden = (connectorConfigSchema[formData.connectorType] || []).filter((field) => field.only && field.only !== formData.direction).map((field) => field.key);
    const applicable = new Set(Object.keys(formData.config).filter((key) => !hidden.includes(key)));
    const config = Object.entries(formData.config).reduce<Record<string, unknown>>((acc, [key, value]) => {
      const trimmed = value.trim();
      if (!trimmed || !applicable.has(key)) return acc;
      if (key === 'port' || key === 'minAgeSeconds') {
        const parsed = Number(trimmed);
        acc[key] = Number.isFinite(parsed) ? parsed : trimmed;
      } else {
        acc[key] = trimmed;
      }
      return acc;
    }, {});

    if (formData.connectorType === 'MQTT' && typeof config.brokerCredentialId === 'string' && String(config.brokerCredentialId).trim()) {
      delete config.username;
      delete config.password;
    }
    return config;
  };

  /**
   * Moves every credential out of the config and into a secret. The backend rejects inline
   * credentials, so the connector keeps only `secretRefs`. An empty field keeps the secret
   * that the edited connector already has.
   */
  const buildConnectorConfigWithSecrets = async (tid: string): Promise<Record<string, unknown>> => {
    const plain = buildConnectorConfig();
    const sensitiveKeys = sensitiveKeysOf(formData.connectorType);
    if (sensitiveKeys.length === 0) return plain;
    return withSecretRefs(tid, plain, sensitiveKeys, editingConnector?.config, `connector.${formData.name || formData.connectorType}`);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!canWriteConnectors) {
      showToast('You do not have permission to manage connectors', 'error');
      return;
    }
    if (!tenantId) return;

    try {
      setSavingConnector(true);

      if (editingConnector) {
        const requiredMissing = fieldsFor(formData.connectorType, formData.direction)
          // Credential fields stay blank when editing; the stored secret is kept.
          .filter((field) => field.required && !field.sensitive && !formData.config[field.key]?.trim())
          .map((field) => field.label);
        if (requiredMissing.length > 0) {
          setError(`Missing required config fields: ${requiredMissing.join(', ')}`);
          return;
        }

        const parsedConfig = await buildConnectorConfigWithSecrets(tenantId);

        const updatePayload: Partial<Connector> = {
          name: formData.name,
          connectorType: formData.connectorType as Connector['connectorType'],
          direction: formData.direction as Connector['direction'],
          description: formData.description,
          config: parsedConfig,
          pollingEnabled: formData.pollingEnabled,
          pollingIntervalSeconds: formData.pollingIntervalSeconds,
        };

        await api.updateConnector(editingConnector.id, updatePayload);
      } else {
        const requiredMissing = fieldsFor(formData.connectorType, formData.direction)
          .filter((field) => field.required && !formData.config[field.key]?.trim())
          .map((field) => field.label);
        if (requiredMissing.length > 0) {
          setError(`Missing required config fields: ${requiredMissing.join(', ')}`);
          return;
        }

        const config = await buildConnectorConfigWithSecrets(tenantId);

        await api.createConnector(
          tenantId,
          formData.name,
          formData.connectorType,
          formData.direction,
          config,
          formData.description,
          { pollingEnabled: formData.pollingEnabled, pollingIntervalSeconds: formData.pollingIntervalSeconds }
        );
      }

      setShowModal(false);
      setEditingConnector(null);
      setFormData({
        name: '',
        connectorType: 'MQTT',
        direction: 'INPUT',
        config: initialConfigByType('MQTT'),
        description: '',
        pollingEnabled: false,
        pollingIntervalSeconds: 60,
      });

      await loadConnectors(tenantId);
      await loadBrokerCredentials(tenantId);
      setError('');
      showToast(editingConnector ? 'Connector updated' : 'Connector created', 'success');
    } catch (err) {
      const apiError = err as ApiError;
      setError(apiError?.response?.data?.error || (err instanceof Error ? err.message : '')
        || (editingConnector ? 'Failed to update connector' : 'Failed to create connector'));
    } finally {
      setSavingConnector(false);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleDelete = async (id: string) => {
    if (!canDeleteConnectors) {
      showToast('You do not have permission to delete connectors', 'error');
      return;
    }
    const referenceCount = connectors.find((connector) => connector.id === id)?.pipelineReferenceCount || 0;
    if (referenceCount > 0) {
      setError(`Connector is referenced by ${referenceCount} pipeline node(s). Remove those references before deleting.`);
      return;
    }
    setDeletingId(id);
    try {
      await api.deleteConnector(id);
      if (tenantId) {
        await loadConnectors(tenantId);
        await loadBrokerCredentials(tenantId);
      }
      setConfirmDeleteId(null);
      setError('');
      showToast('Connector deleted', 'success');
    } catch (caught) {
      const err = caught as ApiError;
      console.error('Error deleting connector:', err);
      setError(err?.response?.data?.error || 'Failed to delete connector');
    } finally {
      setDeletingId(null);
    }
  };

  /**
   * Implements `performToggleConnection` for this source unit.
   */
  const performToggleConnection = async (connector: Connector, options?: { forceDisconnect?: boolean }) => {
    setTogglingId(connector.id);
    try {
      const updated = connector.isActive
        ? await api.disconnectConnector(connector.id, options?.forceDisconnect === true)
        : await api.connectConnector(connector.id);
      setConnectors((prev) => prev.map((c) => (c.id === connector.id ? { ...c, ...updated } : c)));
      showToast(connector.isActive ? 'Connector disabled' : 'Connector enabled', 'success');
    } catch (caught) {
      const err = caught as ApiError;
      if (connector.isActive && err?.response?.status === 409 && options?.forceDisconnect !== true) {
        try {
          const impact = await api.getConnectorImpact(connector.id, impactWindowHours, { activeOnly: true, riskAtLeast: impactRiskAtLeast });
          setDisconnectImpactModal(impact);
          setPendingDisconnectConnector(connector);
          showToast('Disconnect requires confirmation due to active pipeline dependencies', 'error');
        } catch {
          showToast(err?.response?.data?.error || 'Failed to disconnect connector', 'error');
        }
      } else {
        showToast(connector.isActive ? 'Failed to disconnect connector' : 'Failed to connect connector', 'error');
      }
    } finally {
      setTogglingId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleToggleConnection = async (connector: Connector) => {
    if (!canWriteConnectors) {
      showToast('You do not have permission to change connector state', 'error');
      return;
    }

    if (connector.isActive) {
      setTogglingId(connector.id);
      try {
        const impact = await api.getConnectorImpact(connector.id, impactWindowHours, { activeOnly: true });
        if ((impact.activeImpactedPipelineCount || 0) > 0) {
          setDisconnectImpactModal(impact);
          setPendingDisconnectConnector(connector);
          return;
        }
      } catch {
        // if impact lookup fails, allow direct action and rely on backend safety
      } finally {
        setTogglingId(null);
      }
    }

    await performToggleConnection(connector);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleTestConnection = async (connector: Connector) => {
    setTestingId(connector.id);
    try {
      const result = await api.testConnector(connector.id);
      // ok=false means the config is valid but the broker/endpoint rejected the connection
      if (result.ok === false) {
        showToast(result.message || 'Connection test failed', 'error');
      } else {
        showToast(result.message || 'Connector test succeeded', 'success');
      }
    } catch (caught) {
      const err = caught as ApiError;
      const missing = err?.response?.data?.details?.missing;
      if (Array.isArray(missing) && missing.length > 0) {
        showToast(`Missing config: ${missing.join(', ')}`, 'error');
      } else {
        showToast(err?.response?.data?.error || 'Connector test failed', 'error');
      }
    } finally {
      setTestingId(null);
    }
  };

  /**
   * Implements `openCloneModal` for this source unit.
   */
  const openCloneModal = (connector: Connector) => {
    setCloneSource(connector);
    setCloneForm({
      name: `${connector.name} Copy`,
      direction: connector.direction,
      description: connector.description || '',
      keepSecrets: false,
    });
    setShowCloneModal(true);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleCloneConnector = async () => {
    const connector = cloneSource;
    if (!connector) return;
    if (!canWriteConnectors) {
      showToast('You do not have permission to clone connectors', 'error');
      return;
    }
    setCloningId(connector.id);
    try {
      const cloned = await api.cloneConnector(
        connector.id,
        {
          name: cloneForm.name.trim() || `${connector.name} Copy`,
          direction: cloneForm.direction,
          description: cloneForm.description,
          keepSecrets: cloneForm.keepSecrets,
        }
      );
      if (tenantId) await loadConnectors(tenantId);
      showToast(cloned.message || 'Connector cloned as disconnected copy', 'success');
      setShowCloneModal(false);
      setCloneSource(null);
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to clone connector');
    } finally {
      setCloningId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleViewUsage = async (connector: Connector) => {
    setLoadingUsageId(connector.id);
    try {
      const usage = await api.getConnectorReferences(connector.id);
      setUsageModal(usage);
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to load connector usage');
    } finally {
      setLoadingUsageId(null);
    }
  };

  const handleViewImpact = async (
    connector: Connector,
    sinceHours: 1 | 24 | 168 = impactWindowHours,
    options?: { activeOnly?: boolean; riskAtLeast?: 'LOW' | 'MEDIUM' | 'HIGH' }
  ) => {
    setLoadingImpactId(connector.id);
    try {
      const activeOnly = options?.activeOnly ?? impactActiveOnly;
      const riskAtLeast = options?.riskAtLeast ?? impactRiskAtLeast;
      const impact = await api.getConnectorImpact(connector.id, sinceHours, {
        activeOnly,
        riskAtLeast,
      });
      setImpactWindowHours(sinceHours);
      setImpactActiveOnly(activeOnly);
      setImpactRiskAtLeast(riskAtLeast);
      setImpactModal(impact);
    } catch (caught) {
      const err = caught as ApiError;
      setError(err?.response?.data?.error || 'Failed to load connector impact');
    } finally {
      setLoadingImpactId(null);
    }
  };

  /**
   * Opens the ledger of items an inbox connector has read, newest first.
   */
  const handleViewInbox = async (connector: Connector) => {
    setInboxModal(connector);
    setInboxItems([]);
    setLoadingInbox(true);
    try {
      setInboxItems(await api.getConnectorInboxItems(connector.id));
    } catch (caught) {
      const err = caught as ApiError;
      setInboxModal(null);
      setError(err?.response?.data?.error || 'Failed to load inbox items');
    } finally {
      setLoadingInbox(false);
    }
  };

  /**
   * Forgets a failed item so the next poll reads it again, e.g. after the format was fixed.
   */
  const handleRetryInboxItem = async (item: ConnectorInboxItem) => {
    if (!inboxModal) return;
    if (!canWriteConnectors) {
      showToast('You do not have permission to manage connectors', 'error');
      return;
    }
    setRetryingInboxItemId(item.id);
    try {
      await api.retryConnectorInboxItem(inboxModal.id, item.id);
      setInboxItems((prev) => prev.filter((row) => row.id !== item.id));
      showToast(`${item.name} will be read again on the next poll`, 'success');
    } catch (caught) {
      const err = caught as ApiError;
      showToast(err?.response?.data?.error || 'Failed to retry inbox item', 'error');
    } finally {
      setRetryingInboxItemId(null);
    }
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleEdit = (connector: Connector) => {
    if (!canWriteConnectors) return;
    setEditingConnector(connector);
    setModalStatus(null);
    loadModalStatus(connector.id);
    setFormData({
      name: connector.name,
      connectorType: connector.connectorType,
      direction: connector.direction,
      config: initialConfigByType(connector.connectorType, connector.config),
      description: connector.description || '',
      pollingEnabled: connector.pollingEnabled ?? false,
      pollingIntervalSeconds: connector.pollingIntervalSeconds ?? 60,
    });
    setShowModal(true);
  };

  /**
   * Processes the named request, event, or operation.
   */
  const handleOpenCreate = () => {
    if (!canWriteConnectors) return;
    setEditingConnector(null);
    setFormData({
      name: '',
      connectorType: 'MQTT',
      direction: 'INPUT',
      config: initialConfigByType('MQTT'),
      description: '',
      pollingEnabled: false,
      pollingIntervalSeconds: 60,
    });
    setShowModal(true);
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const getTypeColor = (type: string) => {
    switch (type) {
      case 'MQTT': return 'bg-blue-100 text-blue-800';
      case 'REST': return 'bg-green-100 text-green-800';
      case 'WEBSOCKET': return 'bg-purple-100 text-purple-800';
      case 'UDP': return 'bg-orange-100 text-orange-800';
      case 'FILE': return 'bg-gray-100 text-gray-800';
      case 'FTP': return 'bg-cyan-100 text-cyan-800';
      case 'SFTP': return 'bg-teal-100 text-teal-800';
      case 'EMAIL': return 'bg-amber-100 text-amber-800';
      case 'S3':
      case 'ICEBERG':
      case 'JDBC': return 'bg-indigo-100 text-indigo-800';
      default: return 'bg-yellow-100 text-yellow-800';
    }
  };

  /**
   * Retrieves or enumerates the requested state.
   */
  const getDirectionColor = (direction: string) => {
    switch (direction) {
      case 'INPUT': return 'bg-green-100 text-green-800';
      case 'OUTPUT': return 'bg-red-100 text-red-800';
      // 'BOTH' direction removed — INPUT/OUTPUT only
      default: return 'bg-gray-100 text-gray-800';
    }
  };

  if (loading) {
    return (
      <div className="px-4 py-6 sm:px-0">
        <div className="animate-pulse space-y-4">
          <div className="h-8 bg-gray-200 rounded-sm w-1/4"></div>
          <div className="h-32 bg-gray-200 rounded-sm"></div>
        </div>
      </div>
    );
  }

  if (!canReadConnectors) {
    return (
      <div className="px-4 py-6 sm:px-0">
        <div className="card text-center py-12">
          <p className="text-gray-500">You do not have permission to view connectors for this tenant.</p>
        </div>
      </div>
    );
  }

  return (
    <div className="px-4 py-6 sm:px-0">
      {toast && (
        <div className={`fixed top-4 right-4 z-50 px-4 py-3 rounded shadow-lg text-white text-sm ${
          toast.type === 'success' ? 'bg-green-600' : 'bg-red-600'
        }`}>
          {toast.message}
        </div>
      )}

      {revealedBrokerPassword && (
        <div className="mb-4 rounded-sm border border-amber-300 bg-amber-50 px-4 py-3 text-amber-900">
          <div className="flex items-center justify-between gap-3">
            <div>
              <div className="font-semibold text-sm">MQTT broker password (shown once)</div>
              <code className="text-xs break-all">{revealedBrokerPassword}</code>
            </div>
            <button
              onClick={() => setRevealedBrokerPassword('')}
              className="text-xs underline"
            >
              Hide
            </button>
          </div>
        </div>
      )}

      <div className="mb-6 flex justify-between items-center">
        <div>
          <h1 className="text-2xl font-bold text-gray-900">{t('connectors.title')}</h1>
          <p className="mt-1 text-sm text-gray-600">
            Manage protocol interface definitions (MQTT, REST, WebSocket, UDP, FTP, SFTP, e-mail, directories) and to lakehouses (S3, Iceberg, SQL)
          </p>
        </div>
        {canWriteConnectors && (
          <button
            onClick={handleOpenCreate}
            className="btn-primary"
          >
            Create Connector
          </button>
        )}
      </div>

      <div className="card mb-4">
        <div className="grid grid-cols-1 md:grid-cols-4 gap-4">
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">Type Filter</label>
            <select value={filterType} onChange={(e) => setFilterType(e.target.value)} className="input">
              <option value="ALL">All types</option>
              {connectorTypes.map((type) => (
                <option key={type} value={type}>{type}</option>
              ))}
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">Direction Filter</label>
            <select value={filterDirection} onChange={(e) => setFilterDirection(e.target.value)} className="input">
              <option value="ALL">All directions</option>
              {directions.map((direction) => (
                <option key={direction} value={direction}>{direction}</option>
              ))}
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">Status Filter</label>
            <select value={filterActive} onChange={(e) => setFilterActive(e.target.value as 'ALL' | 'ACTIVE' | 'INACTIVE')} className="input">
              <option value="ALL">All statuses</option>
              <option value="ACTIVE">Active</option>
              <option value="INACTIVE">Inactive</option>
            </select>
          </div>
          <div>
            <label className="block text-sm font-medium text-gray-700 mb-1">Search</label>
            <input
              value={filterQuery}
              onChange={(e) => setFilterQuery(e.target.value)}
              className="input"
              placeholder="Name or description"
            />
          </div>
        </div>
      </div>

      {error && (
        <div className="mb-4 bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm">
          {error}
        </div>
      )}

      {connectors.length === 0 ? (
        <div className="card text-center py-12">
          <svg className="mx-auto h-12 w-12 text-gray-400" fill="none" viewBox="0 0 24 24" stroke="currentColor">
            <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M13.828 10.172a4 4 0 00-5.656 0l-4 4a4 4 0 105.656 5.656l1.102-1.101m-.758-4.899a4 4 0 005.656 0l4-4a4 4 0 00-5.656-5.656l-1.1 1.1" />
          </svg>
          <h3 className="mt-2 text-sm font-medium text-gray-900">No connectors</h3>
          <p className="mt-1 text-sm text-gray-500">Get started by creating your first connector.</p>
          {canWriteConnectors && (
            <div className="mt-6">
              <button
                onClick={handleOpenCreate}
                className="btn-primary"
              >
                Create Connector
              </button>
            </div>
          )}
        </div>
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
          {connectors.map((connector) => {
            const connStatus = connectorStatuses[connector.id];
            const agg = aggregateStatus(connStatus);
            return (
            <div key={connector.id} className="card">
              <div className="flex justify-between items-start mb-2">
                <div className="flex items-center gap-2 min-w-0">
                  {statusDot(agg)}
                  <h3 className="text-lg font-semibold text-gray-900 truncate">{connector.name}</h3>
                </div>
                <div className="flex space-x-1 shrink-0">
                  <span className={`px-2 py-1 text-xs font-medium rounded-sm ${getTypeColor(connector.connectorType)}`}>
                    {connector.connectorType}
                  </span>
                  <span className={`px-2 py-1 text-xs font-medium rounded-sm ${getDirectionColor(connector.direction)}`}>
                    {connector.direction}
                  </span>
                  <span className={`px-2 py-1 text-xs font-medium rounded-sm ${connector.isActive ? 'bg-emerald-100 text-emerald-800' : 'bg-gray-100 text-gray-700'}`}>
                    {connector.isActive ? t('common.enabled') : t('common.disabled')}
                  </span>
                </div>
              </div>
              
              {connector.description && (
                <p className="text-sm text-gray-600 mb-3">{connector.description}</p>
              )}

              {connector.connectorType === 'MQTT' && typeof connector.config?.brokerCredentialId === 'string' && connector.config.brokerCredentialId && (
                <p className="text-xs text-blue-700 mb-2">
                  Broker User ID: <code>{connector.config.brokerCredentialId}</code>
                </p>
              )}

              {(isInbox(connector.connectorType) || Boolean((connector.config?.secretRefs as Record<string, unknown> | undefined))) && (
                <p className="text-xs text-slate-600 mb-2">
                  {isInbox(connector.connectorType) && <>Reads waiting items, then acknowledges them at the source.</>}
                  {Boolean((connector.config?.secretRefs as Record<string, unknown> | undefined)) && (
                    <>{(isInbox(connector.connectorType) ? ' ' : '')}Credentials are stored as secrets.</>
                  )}
                </p>
              )}
              
              <div className="text-xs text-gray-500 mb-3">
                Created: {new Date(connector.createdAt).toLocaleDateString()}
                <div>
                  Used in {connector.pipelineReferenceCount || 0} pipeline node(s)
                </div>
              </div>
              
              <div className="flex flex-wrap justify-end gap-x-3 gap-y-1">
                <button
                  onClick={() => handleTestConnection(connector)}
                  disabled={testingId === connector.id}
                  className="text-indigo-600 hover:text-indigo-800 text-sm disabled:opacity-40"
                >
                  {testingId === connector.id ? 'Testing...' : 'Test'}
                </button>
                <button
                  onClick={() => handleViewUsage(connector)}
                  disabled={loadingUsageId === connector.id}
                  className="text-slate-700 hover:text-slate-900 text-sm disabled:opacity-40"
                >
                  {loadingUsageId === connector.id ? 'Loading...' : 'Usage'}
                </button>
                <button
                  onClick={() => handleViewImpact(connector)}
                  disabled={loadingImpactId === connector.id}
                  className="text-amber-700 hover:text-amber-900 text-sm disabled:opacity-40"
                >
                  {loadingImpactId === connector.id ? 'Loading...' : 'Impact'}
                </button>
                {isLakehouse(connector.connectorType) && connector.direction === 'OUTPUT' && (
                  <button onClick={() => setRejectedConnector(connector)} className="text-sky-700 hover:text-sky-900 text-sm">
                    Rejected
                  </button>
                )}
                {(isInbox(connector.connectorType) || isLakehouse(connector.connectorType)) && connector.direction === 'INPUT' && (
                  <button
                    onClick={() => handleViewInbox(connector)}
                    className="text-sky-700 hover:text-sky-900 text-sm"
                  >
                    Items
                  </button>
                )}
                {canWriteConnectors && (
                  <button
                    onClick={() => handleToggleConnection(connector)}
                    disabled={togglingId === connector.id}
                    className="text-emerald-700 hover:text-emerald-900 text-sm disabled:opacity-40"
                  >
                    {togglingId === connector.id ? 'Working...' : connector.isActive ? 'Disable' : 'Enable'}
                  </button>
                )}
                {canWriteConnectors && (
                  <button
                    onClick={() => openCloneModal(connector)}
                    disabled={cloningId === connector.id}
                    title="Clone as disconnected copy (sensitive config removed)"
                    className="text-violet-700 hover:text-violet-900 text-sm disabled:opacity-40"
                  >
                    Clone
                  </button>
                )}
                {canWriteConnectors && (
                  <button
                    onClick={() => handleEdit(connector)}
                    className="text-blue-600 hover:text-blue-800 text-sm"
                  >
                    Edit
                  </button>
                )}
                {canDeleteConnectors && (confirmDeleteId === connector.id ? (
                  <>
                    <span className="text-xs text-gray-500">Delete?</span>
                    <button
                      onClick={() => handleDelete(connector.id)}
                      disabled={deletingId === connector.id}
                      className="text-red-600 hover:text-red-800 text-sm"
                    >
                      {deletingId === connector.id ? 'Deleting...' : 'Yes'}
                    </button>
                    <button
                      onClick={() => setConfirmDeleteId(null)}
                      className="text-gray-500 hover:text-gray-700 text-sm"
                    >
                      No
                    </button>
                  </>
                ) : (
                  <button
                    onClick={() => setConfirmDeleteId(connector.id)}
                    disabled={(connector.pipelineReferenceCount || 0) > 0}
                    title={(connector.pipelineReferenceCount || 0) > 0 ? 'Remove pipeline references before deleting this connector' : undefined}
                    className="text-red-600 hover:text-red-800 text-sm"
                  >
                    Delete
                  </button>
                ))}
              </div>

              {/* Inline status summary — show non-OK checks */}
              {connStatus && connStatus.checks.some((c: StatusCheck) => c.status !== 'OK') && (
                <div className="mt-2 space-y-1">
                  {connStatus.checks.filter((c: StatusCheck) => c.status !== 'OK').map((c: StatusCheck, i: number) => (
                    <div key={i} className={`flex items-start gap-1.5 text-[11px] rounded px-2 py-1 ${
                      c.status === 'ERROR' ? 'bg-red-50 text-red-700' :
                      c.status === 'WARN'  ? 'bg-amber-50 text-amber-700' : 'bg-gray-50 text-gray-500'
                    }`}>
                      <span className="font-semibold shrink-0">{c.name}:</span>
                      <span>{c.message}</span>
                    </div>
                  ))}
                </div>
              )}
            </div>
          );
          })}
        </div>
      )}

      {usageModal && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-2xl w-full mx-4 max-h-[90vh] overflow-y-auto">
            <div className="flex items-start justify-between mb-4 gap-3">
              <div>
                <h2 className="text-xl font-bold">Connector Usage</h2>
                <p className="text-sm text-gray-600">
                  {usageModal.connectorName} is referenced by {usageModal.referenceCount} pipeline node(s).
                </p>
              </div>
              <button className="btn-secondary" onClick={() => setUsageModal(null)}>Close</button>
            </div>
            {usageModal.references.length === 0 ? (
              <p className="text-sm text-gray-500">No pipeline references found.</p>
            ) : (
              <div className="overflow-x-auto">
                <table className="min-w-full text-sm">
                  <thead>
                    <tr className="text-left border-b border-gray-200">
                      <th className="py-2 pr-3">Pipeline</th>
                      <th className="py-2 pr-3">State</th>
                      <th className="py-2 pr-3">Node ID</th>
                      <th className="py-2 pr-3">Node Type</th>
                      <th className="py-2 text-right">Action</th>
                    </tr>
                  </thead>
                  <tbody>
                    {usageModal.references.map((reference) => (
                      <tr key={`${reference.pipelineId}-${reference.nodeId}`} className="border-b border-gray-100 last:border-0">
                        <td className="py-2 pr-3">
                          <div className="font-medium text-gray-900">{reference.pipelineName}</div>
                          <div className="text-xs text-gray-500">{reference.pipelineId}</div>
                        </td>
                        <td className="py-2 pr-3">
                          <span className={`px-2 py-0.5 rounded-sm text-xs ${reference.pipelineIsActive ? 'bg-emerald-100 text-emerald-800' : 'bg-slate-100 text-slate-700'}`}>
                            {reference.pipelineIsActive ? 'Active' : 'Inactive'}
                          </span>
                        </td>
                        <td className="py-2 pr-3"><code>{reference.nodeId}</code></td>
                        <td className="py-2 pr-3">{reference.nodeType}</td>
                        <td className="py-2 text-right">
                          <button
                            className="text-indigo-700 hover:text-indigo-900 text-xs"
                            onClick={() => {
                              setUsageModal(null);
                              navigate(`/pipelines/${reference.pipelineId}`);
                            }}
                          >
                            Open Pipeline
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </div>
      )}

      {impactModal && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-3xl w-full mx-4 max-h-[90vh] overflow-y-auto">
            <div className="flex items-start justify-between mb-4 gap-3">
              <div>
                <h2 className="text-xl font-bold">Connector Impact</h2>
                <p className="text-sm text-gray-600">
                  {impactModal.connectorName} impacts {impactModal.impactedPipelineCount} pipeline(s), {impactModal.referenceCount} node reference(s) over last {impactModal.sinceHours || impactWindowHours}h.
                </p>
              </div>
              <button className="btn-secondary" onClick={() => setImpactModal(null)}>Close</button>
            </div>
            <div className="mb-3 flex items-center gap-2">
              <span className="text-xs text-gray-600">Window:</span>
              {([1, 24, 168] as const).map((hours) => (
                <button
                  key={hours}
                  className={`px-2 py-0.5 rounded-sm text-xs border ${impactWindowHours === hours ? 'border-indigo-500 text-indigo-700 bg-white' : 'border-slate-300 text-slate-700 bg-slate-50'}`}
                  onClick={async () => {
                    if (!impactModal) return;
                    const connector = connectors.find((item) => item.id === impactModal.connectorId);
                    if (!connector) return;
                    await handleViewImpact(connector, hours);
                  }}
                >
                  {hours === 1 ? '1h' : hours === 24 ? '24h' : '7d'}
                </button>
                ))}
            </div>
            <div className="mb-3 flex flex-wrap items-center gap-2 text-xs">
              <span className="text-gray-600">Filters:</span>
              <button
                className={`px-2 py-0.5 rounded-sm border ${impactActiveOnly ? 'border-indigo-500 text-indigo-700 bg-white' : 'border-slate-300 text-slate-700 bg-slate-50'}`}
                onClick={async () => {
                  if (!impactModal) return;
                  const connector = connectors.find((item) => item.id === impactModal.connectorId);
                  if (!connector) return;
                  await handleViewImpact(connector, impactWindowHours, { activeOnly: !impactActiveOnly, riskAtLeast: impactRiskAtLeast });
                }}
              >
                {impactActiveOnly ? 'Active only' : 'All pipelines'}
              </button>
              {(['LOW', 'MEDIUM', 'HIGH'] as const).map((level) => (
                <button
                  key={level}
                  className={`px-2 py-0.5 rounded-sm border ${impactRiskAtLeast === level ? 'border-indigo-500 text-indigo-700 bg-white' : 'border-slate-300 text-slate-700 bg-slate-50'}`}
                  onClick={async () => {
                    if (!impactModal) return;
                    const connector = connectors.find((item) => item.id === impactModal.connectorId);
                    if (!connector) return;
                    await handleViewImpact(connector, impactWindowHours, { activeOnly: impactActiveOnly, riskAtLeast: level });
                  }}
                >
                  {level}+
                </button>
              ))}
            </div>
            <div className="mb-3 flex flex-wrap gap-3 text-xs text-gray-700">
              <span>
                High risk: <strong>{impactModal.highRiskCount ?? impactModal.impactedPipelines.filter((p) => p.riskLevel === 'HIGH').length}</strong>
              </span>
              <span>
                Medium risk: <strong>{impactModal.mediumRiskCount ?? impactModal.impactedPipelines.filter((p) => p.riskLevel === 'MEDIUM').length}</strong>
              </span>
              <span>
                Low risk: <strong>{impactModal.lowRiskCount ?? impactModal.impactedPipelines.filter((p) => p.riskLevel === 'LOW').length}</strong>
              </span>
              <span>
                Active impacted: <strong>{impactModal.activeImpactedPipelineCount ?? impactModal.impactedPipelines.filter((p) => p.pipelineIsActive).length}</strong>
              </span>
            </div>
            {impactModal.impactedPipelines.length === 0 ? (
              <p className="text-sm text-gray-500">No impacted pipelines found.</p>
            ) : (
              <div className="overflow-x-auto">
                <table className="min-w-full text-sm">
                  <thead>
                    <tr className="text-left border-b border-gray-200">
                      <th className="py-2 pr-3">Pipeline</th>
                      <th className="py-2 pr-3">Risk</th>
                      <th className="py-2 pr-3">State</th>
                      <th className="py-2 pr-3">Node refs</th>
                      <th className="py-2 pr-3">Recent health</th>
                      <th className="py-2 pr-3">Latest run</th>
                      <th className="py-2 text-right">Action</th>
                    </tr>
                  </thead>
                  <tbody>
                    {impactModal.impactedPipelines.map((pipeline) => (
                      <tr key={pipeline.pipelineId} className="border-b border-gray-100 last:border-0">
                        <td className="py-2 pr-3">
                          <div className="font-medium text-gray-900">{pipeline.pipelineName}</div>
                          <div className="text-xs text-gray-500">{pipeline.pipelineId}</div>
                        </td>
                        <td className="py-2 pr-3">
                          <div className="flex items-center gap-1">
                            <span className={`px-2 py-0.5 rounded text-xs ${
                              pipeline.riskLevel === 'HIGH'
                                ? 'bg-red-100 text-red-800'
                                : pipeline.riskLevel === 'MEDIUM'
                                  ? 'bg-amber-100 text-amber-800'
                                  : 'bg-emerald-100 text-emerald-800'
                            }`}>
                              {pipeline.riskLevel || 'LOW'}
                            </span>
                            <span className="text-xs text-gray-500">{pipeline.impactPriorityScore ?? 0}</span>
                          </div>
                        </td>
                        <td className="py-2 pr-3">
                          <span className={`px-2 py-0.5 rounded-sm text-xs ${pipeline.pipelineIsActive ? 'bg-emerald-100 text-emerald-800' : 'bg-slate-100 text-slate-700'}`}>
                            {pipeline.pipelineIsActive ? 'Active' : 'Inactive'}
                          </span>
                        </td>
                        <td className="py-2 pr-3">{pipeline.nodeReferenceCount}</td>
                        <td className="py-2 pr-3 text-xs">
                          <div>Runs: <strong>{pipeline.recentRuns ?? 0}</strong></div>
                          <div>Failed: <strong>{pipeline.recentFailedRuns ?? 0}</strong></div>
                          <div>In-flight: <strong>{pipeline.recentInFlightRuns ?? 0}</strong></div>
                          <div>Success: <strong>{Math.round((pipeline.recentSuccessRate ?? 0) * 100)}%</strong></div>
                        </td>
                        <td className="py-2 pr-3">
                          {pipeline.latestRunStatus ? (
                            <div className="text-xs">
                              <div>
                                {pipeline.latestRunStatus}
                                {pipeline.latestRunStartedAt ? ` (${new Date(pipeline.latestRunStartedAt).toLocaleString()})` : ''}
                              </div>
                              {pipeline.latestFailedRunId && (
                                <div className="text-red-700" title={pipeline.latestFailedRunErrorMessage || ''}>
                                  Latest failure: {pipeline.latestFailedRunStartedAt ? new Date(pipeline.latestFailedRunStartedAt).toLocaleString() : 'unknown'}
                                </div>
                              )}
                            </div>
                          ) : (
                            <span className="text-xs text-gray-500">No runs</span>
                          )}
                        </td>
                        <td className="py-2 text-right">
                          <div className="flex items-center justify-end gap-2">
                            <button
                              className="text-indigo-700 hover:text-indigo-900 text-xs"
                              onClick={() => {
                                setImpactModal(null);
                                navigate(`/pipelines/${pipeline.pipelineId}`);
                              }}
                            >
                              Edit
                            </button>
                            <button
                              className="text-amber-700 hover:text-amber-900 text-xs"
                              onClick={() => {
                                setImpactModal(null);
                                const targetRunId = pipeline.latestFailedRunId || pipeline.latestRunId;
                                const params = new URLSearchParams({ focusPipelineId: pipeline.pipelineId });
                                if (targetRunId) params.set('focusRunId', targetRunId);
                                navigate(`/pipelines?${params.toString()}`);
                              }}
                            >
                              Triage Runs
                            </button>
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </div>
      )}

      {disconnectImpactModal && pendingDisconnectConnector && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-2xl w-full mx-4 max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-2">Confirm Disconnect</h2>
            <p className="text-sm text-gray-700 mb-3">
              Disconnecting <strong>{pendingDisconnectConnector.name}</strong> affects
              {' '}<strong>{disconnectImpactModal.activeImpactedPipelineCount || 0}</strong> active pipeline(s).
            </p>
            <div className="grid grid-cols-3 gap-2 mb-4 text-xs">
              <div className="rounded-sm border border-red-200 bg-red-50 p-2 text-red-800">
                High risk: <strong>{disconnectImpactModal.highRiskCount || 0}</strong>
              </div>
              <div className="rounded-sm border border-amber-200 bg-amber-50 p-2 text-amber-800">
                Medium risk: <strong>{disconnectImpactModal.mediumRiskCount || 0}</strong>
              </div>
              <div className="rounded-sm border border-emerald-200 bg-emerald-50 p-2 text-emerald-800">
                Low risk: <strong>{disconnectImpactModal.lowRiskCount || 0}</strong>
              </div>
            </div>
            <div className="max-h-48 overflow-y-auto border border-gray-200 rounded-sm p-2 text-xs text-gray-700 mb-4">
              {disconnectImpactModal.impactedPipelines.slice(0, 8).map((pipeline) => (
                <div key={pipeline.pipelineId} className="py-1 border-b border-gray-100 last:border-0">
                  <strong>{pipeline.pipelineName}</strong> - {pipeline.riskLevel || 'LOW'} risk, latest {pipeline.latestRunStatus || 'N/A'}
                </div>
              ))}
            </div>
            <div className="flex justify-end gap-2">
              <button
                className="btn-secondary"
                onClick={() => {
                  setDisconnectImpactModal(null);
                  setPendingDisconnectConnector(null);
                }}
              >
                Cancel
              </button>
              <button
                className="btn-primary bg-red-600 hover:bg-red-700"
                onClick={async () => {
                  const target = pendingDisconnectConnector;
                  setDisconnectImpactModal(null);
                  setPendingDisconnectConnector(null);
                  if (target) await performToggleConnection(target, { forceDisconnect: true });
                }}
              >
                Disconnect Anyway
              </button>
            </div>
          </div>
        </div>
      )}

      {rejectedConnector && (
        <RejectedRecords connector={rejectedConnector} canWrite={canWriteConnectors} onClose={() => setRejectedConnector(null)} />
      )}

      {inboxModal && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-4xl w-full mx-4 max-h-[90vh] overflow-y-auto">
            <div className="flex items-start justify-between mb-4 gap-3">
              <div>
                <h2 className="text-xl font-bold">Read Items — {inboxModal.name}</h2>
                <p className="text-sm text-gray-600">
                  Every item this connector has read, newest first. An item is acknowledged at the source
                  only after its data is in the queue, so nothing is lost. FAILED items stay at the source
                  and can be read again after the settings were fixed.
                </p>
              </div>
              <button className="btn-secondary" onClick={() => setInboxModal(null)}>Close</button>
            </div>
            {loadingInbox ? (
              <p className="text-sm text-gray-500">Loading items…</p>
            ) : inboxItems.length === 0 ? (
              <p className="text-sm text-gray-500">
                Nothing read yet. Items appear here after the first poll finds something at the source.
              </p>
            ) : (
              <div className="overflow-x-auto max-h-96">
                <table className="min-w-full text-sm">
                  <thead>
                    <tr className="text-left border-b border-gray-200">
                      <th className="py-2 pr-3">Item</th>
                      <th className="py-2 pr-3">Size</th>
                      <th className="py-2 pr-3">State</th>
                      <th className="py-2 pr-3">Chunks</th>
                      <th className="py-2 pr-3">Records</th>
                      <th className="py-2 pr-3">Seen</th>
                      <th className="py-2 pr-3">Acknowledged</th>
                      <th className="py-2 text-right">Action</th>
                    </tr>
                  </thead>
                  <tbody>
                    {inboxItems.map((item) => (
                      <tr key={item.id} className="border-b border-gray-100 last:border-0 align-top">
                        <td className="py-2 pr-3">
                          <div className="font-medium text-gray-900 break-all">{item.name}</div>
                          {item.error && <div className="text-xs text-red-700 break-all">{item.error}</div>}
                        </td>
                        <td className="py-2 pr-3 whitespace-nowrap">{item.size != null ? `${item.size} B` : '—'}</td>
                        <td className="py-2 pr-3">
                          <span className={`px-2 py-0.5 rounded-sm text-xs ${
                            item.status === 'DONE' ? 'bg-emerald-100 text-emerald-800'
                              : item.status === 'FAILED' ? 'bg-red-100 text-red-800'
                              : 'bg-amber-100 text-amber-800'
                          }`}>
                            {item.status}
                          </span>
                        </td>
                        <td className="py-2 pr-3">{item.chunks}</td>
                        <td className="py-2 pr-3">{item.records ?? '—'}</td>
                        <td className="py-2 pr-3 whitespace-nowrap">{new Date(item.firstSeenAt).toLocaleString()}</td>
                        <td className="py-2 pr-3 whitespace-nowrap">
                          {item.acknowledgedAt ? new Date(item.acknowledgedAt).toLocaleString() : '—'}
                        </td>
                        <td className="py-2 text-right">
                          {item.status === 'FAILED' && (
                            <button
                              className="text-indigo-700 hover:text-indigo-900 text-xs disabled:opacity-40"
                              disabled={!canWriteConnectors || retryingInboxItemId === item.id}
                              onClick={() => void handleRetryInboxItem(item)}
                            >
                              {retryingInboxItemId === item.id ? 'Retrying…' : 'Retry on next poll'}
                            </button>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </div>
      )}

      {canManageBrokerUsers && (
        <div className="card mt-6">
          <div className="flex items-start justify-between mb-3 gap-3">
            <div>
              <h2 className="text-lg font-semibold text-slate-900 dark:text-slate-100">Integrated MQTT Broker Users</h2>
              <p className="text-sm text-slate-600 dark:text-slate-300">
                Tenant-scoped broker credentials for the bundled Mosquitto broker. These are separate from app login users.
              </p>
            </div>
            <button onClick={openCreateBrokerCredential} className="btn-primary text-sm">Create Broker User</button>
          </div>

          {brokerCredentials.length === 0 ? (
            <p className="text-sm text-slate-500">No MQTT broker users configured for this tenant.</p>
          ) : (
            <div className="overflow-x-auto">
              <table className="min-w-full divide-y divide-slate-200 dark:divide-slate-700 text-sm">
                <thead className="bg-slate-50 dark:bg-slate-800">
                  <tr>
                    <th className="px-3 py-2 text-left font-medium text-slate-600 dark:text-slate-300">Name</th>
                    <th className="px-3 py-2 text-left font-medium text-slate-600 dark:text-slate-300">Username</th>
                    <th className="px-3 py-2 text-left font-medium text-slate-600 dark:text-slate-300">Allowed Topics</th>
                    <th className="px-3 py-2 text-left font-medium text-slate-600 dark:text-slate-300">Status</th>
                    <th className="px-3 py-2 text-right font-medium text-slate-600 dark:text-slate-300">Actions</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100 dark:divide-slate-800">
                  {brokerCredentials.map((credential) => (
                    <tr key={credential.id}>
                      <td className="px-3 py-2 text-slate-800 dark:text-slate-200">{credential.name}</td>
                      <td className="px-3 py-2"><code>{credential.username}</code></td>
                      <td className="px-3 py-2">
                        <div className="flex flex-wrap gap-1">
                          {credential.allowedTopics.map((topic) => (
                            <span key={`${credential.id}-${topic}`} className="rounded-sm bg-slate-100 dark:bg-slate-800 px-2 py-0.5 text-xs">
                              {topic}
                            </span>
                          ))}
                        </div>
                      </td>
                      <td className="px-3 py-2">
                        <span className={`text-xs px-2 py-0.5 rounded-sm ${credential.isActive ? 'bg-emerald-100 text-emerald-800' : 'bg-slate-200 text-slate-700'}`}>
                          {credential.isActive ? 'Active' : 'Inactive'}
                        </span>
                        <div className="text-xs text-slate-500 mt-1">
                          In use by {credential.referenceCount || 0} connector(s)
                        </div>
                      </td>
                      <td className="px-3 py-2 text-right space-x-2">
                        <button className="text-indigo-700 hover:text-indigo-900" onClick={() => openEditBrokerCredential(credential)}>
                          Edit
                        </button>
                        <button
                          className="text-emerald-700 hover:text-emerald-900"
                          onClick={() => handleRotateBrokerCredentialPassword(credential)}
                          disabled={rotatingBrokerCredentialId === credential.id}
                        >
                          {rotatingBrokerCredentialId === credential.id ? 'Rotating...' : 'Rotate Password'}
                        </button>
                        <button
                          className="text-red-700 hover:text-red-900"
                          onClick={() => handleDeleteBrokerCredential(credential.id)}
                          disabled={deletingBrokerCredentialId === credential.id || (credential.referenceCount || 0) > 0}
                          title={(credential.referenceCount || 0) > 0 ? 'Remove connector references before deleting' : undefined}
                        >
                          {deletingBrokerCredentialId === credential.id ? 'Deleting...' : 'Delete'}
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {showModal && canWriteConnectors && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-md w-full mx-4 max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-4">
              {editingConnector ? 'Edit Connector' : 'Create Connector'}
            </h2>
            
            <ComponentTabs tenantId={tenantId} resourceType="connector" resourceId={editingConnector?.id} onClose={() => setShowModal(false)}>
            <form onSubmit={handleSubmit}>
              <div className="space-y-4">
                <div>
                  <label htmlFor="connector-name" className="block text-sm font-medium text-gray-700 mb-1">
                    Name
                  </label>
                  <input
                    id="connector-name"
                    type="text"
                    required
                    value={formData.name}
                    onChange={(e) => setFormData({ ...formData, name: e.target.value })}
                    className="input"
                    placeholder="My MQTT Broker"
                  />
                </div>
                
                <div>
                  <label htmlFor="connector-type" className="block text-sm font-medium text-gray-700 mb-1">
                    Type
                  </label>
                  <select
                    id="connector-type"
                    value={formData.connectorType}
                    onChange={(e) => {
                      const nextType = e.target.value as ConnectorType;
                      setFormData({
                        ...formData,
                        connectorType: nextType,
                        // Inbox types only read; they have no output side.
                        direction: isInbox(nextType) ? 'INPUT' : isLakehouse(nextType) && !isLakehouse(formData.connectorType) ? 'OUTPUT' : formData.direction,
                        pollingEnabled: isInbox(nextType) || isLakehouse(nextType) ? true : formData.pollingEnabled,
                        config: initialConfigByType(nextType, formData.config),
                      });
                    }}
                    className="input"
                  >
                    {connectorTypes.map((type) => (
                      <option key={type} value={type}>{typeLabels[type] ?? type}{isInbox(type) ? ' (inbox)' : ''}</option>
                    ))}
                  </select>
                </div>
                
                <div>
                  <label htmlFor="connector-direction" className="block text-sm font-medium text-gray-700 mb-1">
                    Direction
                  </label>
                  <select
                    id="connector-direction"
                    value={formData.direction}
                    onChange={(e) => setFormData({ ...formData, direction: e.target.value as Connector['direction'] })}
                    className="input"
                    disabled={isInbox(formData.connectorType)}
                    title={isInbox(formData.connectorType) ? 'Inbox connectors only receive data' : undefined}
                  >
                    {directions.map((dir) => (
                      <option key={dir} value={dir}>{dir}</option>
                    ))}
                  </select>
                </div>
                
                <div className="rounded-sm border border-slate-200 dark:border-slate-700 p-3">
                  <label className="block text-sm font-medium text-slate-700 dark:text-slate-200 mb-2">
                    {formData.connectorType} Configuration
                  </label>
                  {formData.connectorType === 'MQTT' && (
                    <div className="mb-3 rounded-sm border border-blue-200 dark:border-blue-900 bg-blue-50 dark:bg-blue-950/30 p-2">
                      <p className="text-xs text-blue-900 dark:text-blue-200 mb-2">
                        Quick setup: use the integrated broker or localhost, then adjust as needed.
                      </p>
                      {brokerCredentials.length > 0 && (
                        <div className="mb-2">
                          <label className="block text-xs font-medium text-blue-900 dark:text-blue-200 mb-1">
                            Broker User Credential
                          </label>
                          <select
                            className="input text-sm"
                            value={formData.config.brokerCredentialId || ''}
                            onChange={(e) => {
                              const credentialId = e.target.value;
                              const selectedCredential = brokerCredentials.find((c) => c.id === credentialId);
                              setFormData((prev) => ({
                                ...prev,
                                config: {
                                  ...prev.config,
                                  brokerCredentialId: credentialId,
                                  username: credentialId ? '' : prev.config.username,
                                  password: credentialId ? '' : prev.config.password,
                                  topic: prev.config.topic?.trim()
                                    ? prev.config.topic
                                    : (selectedCredential?.allowedTopics?.[0] || prev.config.topic || ''),
                                },
                              }));
                            }}
                          >
                            <option value="">No broker credential</option>
                            {brokerCredentials.map((credential) => (
                              <option key={credential.id} value={credential.id}>
                                {credential.name} ({credential.username})
                              </option>
                            ))}
                          </select>
                          <p className="text-[11px] text-blue-800 dark:text-blue-300 mt-1">
                            Uses tenant-scoped MQTT broker users managed below.
                          </p>
                          {!!(formData.config.brokerCredentialId || '').trim() && (
                            <p className="text-[11px] text-blue-800 dark:text-blue-300 mt-1">
                              Username/password fields are locked and managed by the selected broker credential.
                            </p>
                          )}
                        </div>
                      )}
                      <div className="flex flex-wrap gap-2">
                        <button
                          type="button"
                          onClick={() => applyMqttPreset('internal')}
                          className="px-2 py-1 text-xs rounded-sm border border-blue-300 text-blue-800 bg-white hover:bg-blue-100"
                        >
                          Use {mqttDefaults?.integratedBrokerLabel || 'Integrated Broker'}
                        </button>
                        <button
                          type="button"
                          onClick={() => applyMqttPreset('external')}
                          className="px-2 py-1 text-xs rounded-sm border border-blue-300 text-blue-800 bg-white hover:bg-blue-100"
                        >
                          Use Localhost
                        </button>
                      </div>
                      <div className="mt-2 text-[11px] text-blue-800 dark:text-blue-300">
                        <div>Internal: <code>{mqttDefaults?.internalBrokerUrl || 'mqtt://mosquitto:1883'}</code></div>
                        <div>External: <code>{mqttDefaults?.externalBrokerUrl || 'mqtt://localhost:1883'}</code></div>
                      </div>
                    </div>
                  )}
                  <div className="grid grid-cols-1 gap-3">
                    {fieldsFor(formData.connectorType, formData.direction).map((field) => {
                      const locked =
                        formData.connectorType === 'MQTT'
                        && Boolean((formData.config.brokerCredentialId || '').trim())
                        && (field.key === 'username' || field.key === 'password');
                      const stored = Boolean(field.sensitive) && hasSecret(editingConnector?.config, field.key);
                      const placeholder = stored
                        ? 'stored as a secret — leave empty to keep'
                        : field.placeholder;
                      return (
                        <div key={field.key}>
                          <div className="flex items-baseline gap-1 mb-1">
                            <label htmlFor={`connector-${field.key}`} className="block text-sm text-slate-600 dark:text-slate-300">
                              {field.label}
                            </label>
                            {field.required && <span className="text-sm text-red-600" title="required">*</span>}
                            {stored && <span className="text-xs text-emerald-700">secret stored</span>}
                          </div>
                          {field.type === 'select' ? (
                            <select
                              id={`connector-${field.key}`}
                              value={formData.config[field.key] || ''}
                              onChange={(e) => setFormData({
                                ...formData,
                                config: { ...formData.config, [field.key]: e.target.value },
                              })}
                              className="input"
                            >
                              <option value="">platform default</option>
                              {(field.options || []).map((option) => (
                                <option key={option} value={option}>{option}</option>
                              ))}
                            </select>
                          ) : field.type === 'textarea' ? (
                            <textarea
                              id={`connector-${field.key}`}
                              rows={4}
                              value={formData.config[field.key] || ''}
                              onChange={(e) => setFormData({
                                ...formData,
                                config: { ...formData.config, [field.key]: e.target.value },
                              })}
                              className="input font-mono text-xs"
                              placeholder={placeholder}
                              disabled={locked}
                            />
                          ) : (
                            <input
                              id={`connector-${field.key}`}
                              type={field.type || 'text'}
                              value={formData.config[field.key] || ''}
                              onChange={(e) => setFormData({
                                ...formData,
                                config: { ...formData.config, [field.key]: e.target.value },
                              })}
                              className="input"
                              placeholder={placeholder}
                              required={field.required && !editingConnector}
                              disabled={locked}
                            />
                          )}
                          {field.hint && <p className="text-xs text-slate-500 mt-1">{field.hint}</p>}
                        </div>
                      );
                    })}
                  </div>
                  <p className="mt-2 text-xs text-slate-500">
                    Direction: <strong>{formData.direction}</strong> — INPUT connectors receive data; OUTPUT connectors deliver data.
                  </p>
                  {isInbox(formData.connectorType) && formData.direction === 'INPUT' && (
                    <p className="mt-2 text-xs text-blue-800 dark:text-blue-300">
                      Fire-and-forget: every waiting item is queued first and acknowledged at the source afterwards,
                      so a sender that only drops a file or sends a mail loses nothing. Failed items are listed in
                      the item ledger of this connector.
                    </p>
                  )}
                  {formData.direction === 'INPUT' && supportsPolling(formData.connectorType) && (
                    <div className="mt-3 space-y-2">
                      <div className="flex items-center gap-3">
                        <label className="flex items-center gap-2 text-sm cursor-pointer">
                          <input
                            type="checkbox"
                            checked={formData.pollingEnabled}
                            onChange={(e) => setFormData((prev) => ({ ...prev, pollingEnabled: e.target.checked }))}
                            className="rounded-sm"
                          />
                          <span className="font-medium text-gray-700">Enable polling</span>
                        </label>
                        <span className="text-xs text-slate-400">
                          {isInbox(formData.connectorType)
                            ? '(platform reads the waiting items on this interval)'
                            : '(platform periodically fetches from this connector)'}
                        </span>
                      </div>
                      {formData.pollingEnabled && (
                        <div>
                          <label className="block text-xs font-medium text-gray-600 mb-1">Poll interval (seconds)</label>
                          <input
                            type="number"
                            min={5}
                            max={86400}
                            value={formData.pollingIntervalSeconds}
                            onChange={(e) => setFormData((prev) => ({ ...prev, pollingIntervalSeconds: Number(e.target.value) || 60 }))}
                            className="input w-32"
                          />
                        </div>
                      )}
                    </div>
                  )}
                </div>
                
                <div>
                  <label className="block text-sm font-medium text-gray-700 mb-1">
                    Description
                  </label>
                  <textarea
                    value={formData.description}
                    onChange={(e) => setFormData({ ...formData, description: e.target.value })}
                    className="input"
                    rows={2}
                    placeholder="Optional description"
                  />
                </div>
              </div>
              
              {/* Runtime status — shown only when editing an existing connector */}
              {editingConnector && (
                <div className="mt-4 rounded-sm border border-slate-200 p-3">
                  <div className="flex items-center justify-between mb-2">
                    <span className="text-sm font-medium text-slate-700">Runtime status</span>
                    <button
                      type="button"
                      onClick={() => loadModalStatus(editingConnector.id)}
                      disabled={loadingModalStatus}
                      className="text-xs text-slate-500 hover:text-slate-700 disabled:opacity-40"
                    >
                      {loadingModalStatus ? 'Refreshing…' : '↻ Refresh'}
                    </button>
                  </div>
                  {loadingModalStatus && !modalStatus ? (
                    <p className="text-xs text-slate-400">Loading…</p>
                  ) : modalStatus ? (
                    <div className="space-y-1">
                      {modalStatus.checks.map((check: StatusCheck, i: number) => (
                        <div key={i} className={`flex items-start gap-2 text-xs rounded px-2 py-1.5 ${
                          check.status === 'OK'      ? 'bg-green-50 text-green-800' :
                          check.status === 'ERROR'   ? 'bg-red-50 text-red-800' :
                          check.status === 'WARN'    ? 'bg-amber-50 text-amber-800' :
                                                       'bg-gray-50 text-gray-600'
                        }`}>
                          <span className="mt-px shrink-0">
                            {check.status === 'OK' ? '✓' : check.status === 'ERROR' ? '✗' : check.status === 'WARN' ? '⚠' : '?'}
                          </span>
                          <div className="min-w-0">
                            <span className="font-medium">{check.name}</span>
                            {check.message && <span className="ml-1 opacity-80">{check.message}</span>}
                            {check.detail && <div className="mt-0.5 opacity-70 break-all">{check.detail}</div>}
                          </div>
                        </div>
                      ))}
                    </div>
                  ) : (
                    <p className="text-xs text-slate-400">No status available</p>
                  )}
                </div>
              )}

              <div className="mt-6 flex justify-end space-x-3">
                <button
                  type="button"
                  onClick={() => {
                    setShowModal(false);
                    setEditingConnector(null);
                  }}
                  className="btn-secondary"
                >
                  Cancel
                </button>
                <button
                  type="submit"
                  disabled={savingConnector}
                  className="btn-primary"
                >
                  {savingConnector ? 'Saving...' : editingConnector ? 'Save Changes' : 'Create'}
                </button>
              </div>
            </form>
            </ComponentTabs>
          </div>
        </div>
      )}

      {showCloneModal && cloneSource && canWriteConnectors && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white rounded-lg p-6 max-w-md w-full mx-4 max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-4">Clone Connector</h2>
            <div className="space-y-4">
              <div className="text-sm text-gray-600">
                Cloning <strong>{cloneSource.name}</strong>. New connector starts disconnected.
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">Name</label>
                <input
                  className="input"
                  value={cloneForm.name}
                  onChange={(e) => setCloneForm((prev) => ({ ...prev, name: e.target.value }))}
                />
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">Direction</label>
                <select
                  className="input"
                  value={cloneForm.direction}
                  onChange={(e) => setCloneForm((prev) => ({ ...prev, direction: e.target.value as Connector['direction'] }))}
                >
                  {directions.map((dir) => (
                    <option key={dir} value={dir}>{dir}</option>
                  ))}
                </select>
              </div>
              <div>
                <label className="block text-sm font-medium text-gray-700 mb-1">Description</label>
                <textarea
                  className="input"
                  rows={2}
                  value={cloneForm.description}
                  onChange={(e) => setCloneForm((prev) => ({ ...prev, description: e.target.value }))}
                />
              </div>
              <label className="flex items-center gap-2 text-sm text-gray-700">
                <input
                  type="checkbox"
                  checked={cloneForm.keepSecrets}
                  onChange={(e) => setCloneForm((prev) => ({ ...prev, keepSecrets: e.target.checked }))}
                />
                Keep sensitive config (tokens/passwords)
              </label>
              <p className="text-xs text-gray-500">
                Recommended: keep this unchecked so cloned connectors are safer by default.
              </p>
            </div>
            <div className="mt-6 flex justify-end gap-2">
              <button
                className="btn-secondary"
                onClick={() => {
                  setShowCloneModal(false);
                  setCloneSource(null);
                }}
              >
                Cancel
              </button>
              <button
                className="btn-primary"
                onClick={() => void handleCloneConnector()}
                disabled={cloningId === cloneSource.id}
              >
                {cloningId === cloneSource.id ? 'Cloning...' : 'Clone Connector'}
              </button>
            </div>
          </div>
        </div>
      )}

      {showBrokerModal && canManageBrokerUsers && (
        <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50">
          <div className="bg-white dark:bg-slate-900 rounded-lg p-6 max-w-lg w-full mx-4 max-h-[90vh] overflow-y-auto">
            <h2 className="text-xl font-bold mb-4 text-slate-900 dark:text-slate-100">
              {editingBrokerCredential ? 'Edit MQTT Broker User' : 'Create MQTT Broker User'}
            </h2>
            <form onSubmit={handleSaveBrokerCredential} className="space-y-4">
              <div>
                <label className="block text-sm font-medium mb-1">Display Name</label>
                <input className="input" value={brokerForm.name} onChange={(e) => setBrokerForm((prev) => ({ ...prev, name: e.target.value }))} required />
              </div>
              <div>
                <label className="block text-sm font-medium mb-1">Broker Username</label>
                <input
                  className="input"
                  value={brokerForm.username}
                  onChange={(e) => setBrokerForm((prev) => ({ ...prev, username: e.target.value }))}
                  placeholder="optional; auto-generated if empty"
                  disabled={Boolean(editingBrokerCredential)}
                />
              </div>
              <div>
                <label className="block text-sm font-medium mb-1">Password {editingBrokerCredential ? '(leave blank to keep current)' : '(optional auto-generate)'}</label>
                <input
                  className="input"
                  type="password"
                  value={brokerForm.password}
                  onChange={(e) => setBrokerForm((prev) => ({ ...prev, password: e.target.value }))}
                />
              </div>
              <div>
                <label className="block text-sm font-medium mb-1">Allowed Topics (one per line or comma separated)</label>
                <textarea
                  className="input"
                  rows={4}
                  value={brokerForm.allowedTopicsText}
                  onChange={(e) => setBrokerForm((prev) => ({ ...prev, allowedTopicsText: e.target.value }))}
                  placeholder="dataturntable/events/#"
                />
              </div>
              <label className="flex items-center gap-2 text-sm">
                <input
                  type="checkbox"
                  checked={brokerForm.isActive}
                  onChange={(e) => setBrokerForm((prev) => ({ ...prev, isActive: e.target.checked }))}
                />
                Credential is active
              </label>

              <div className="flex justify-end gap-2 pt-2">
                <button
                  type="button"
                  className="btn-secondary"
                  onClick={() => {
                    setShowBrokerModal(false);
                    setEditingBrokerCredential(null);
                  }}
                >
                  Cancel
                </button>
                <button type="submit" className="btn-primary" disabled={savingBrokerCredential}>
                  {savingBrokerCredential ? 'Saving...' : editingBrokerCredential ? 'Save Changes' : 'Create User'}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
