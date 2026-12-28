export const connectorTypes = ['MQTT', 'REST', 'WEBSOCKET', 'UDP', 'FILE', 'FTP', 'SFTP', 'EMAIL', 'S3', 'ICEBERG', 'JDBC', 'CUSTOM'] as const;
export const directions = ['INPUT', 'OUTPUT'] as const;
export type ConnectorType = typeof connectorTypes[number];

/** Pull connectors polled as inboxes: the platform reads items and acknowledges them at the source. */
const inboxTypes = ['FILE', 'FTP', 'SFTP', 'EMAIL'] as const;
/** Third-party lakehouses: read like an inbox, written in batches. */
const lakehouseTypes = ['S3', 'ICEBERG', 'JDBC'] as const;
const pollingTypes = ['REST', ...inboxTypes, ...lakehouseTypes] as const;
export const typeLabels: Partial<Record<ConnectorType, string>> = {
  S3: 'connectors.s3StorageParquetCsvJson',
  ICEBERG: 'connectors.icebergTableRestCatalog',
  JDBC: 'connectors.sqlTableTrinoPostgresqlDatabricks',
};

export const isInbox = (type: ConnectorType) => (inboxTypes as readonly string[]).includes(type);
export const isLakehouse = (type: ConnectorType) => (lakehouseTypes as readonly string[]).includes(type);
export const supportsPolling = (type: ConnectorType) => (pollingTypes as readonly string[]).includes(type);

/** One setting in a connector or connection form; texts are translation keys unless they are the same everywhere. */
export type ConnectorConfigField = {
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
  { key: 'pattern', label: 'connectors.fileNamePattern', placeholder: '*.csv', hint: 'connectors.globOnTheItemNameEmptyReadsEveryFile' },
  { key: 'format', label: 'connectors.format', type: 'select', options: formatOptions, hint: 'connectors.autoDecidesByFileExtensionAndContent' },
];

const s3KeyFields: ConnectorConfigField[] = [
  { key: 'accessKeyId', label: 'connectors.accessKeyId' },
  { key: 'secretAccessKey', label: 'connectors.secretAccessKey', type: 'password', sensitive: true },
  { key: 'pathStyle', label: 'connectors.pathStyleAddresses', type: 'select', options: ['true', 'false'], hint: 'connectors.defaultOnWhenAnEndpointIsSetOffFor' },
];

/** Lakehouse targets are written in batches: one write per record would leave countless tiny files. */
const batchFields: ConnectorConfigField[] = [
  { key: 'flushSeconds', label: 'connectors.writeEveryS', type: 'number', only: 'OUTPUT', placeholder: '60', hint: 'connectors.recordsAreCollectedAndWrittenTogether' },
  { key: 'maxBatchRecords', label: 'connectors.writeAtRecords', type: 'number', only: 'OUTPUT', placeholder: '10000', hint: 'connectors.writesEarlierWhenThisManyRecordsAre' },
];

export const fieldsFor = (type: ConnectorType, direction: string) =>
  (connectorConfigSchema[type] || []).filter((field) => !field.only || field.only === direction);

export const connectorConfigSchema: Record<ConnectorType, ConnectorConfigField[]> = {
  MQTT: [
    {
      key: 'broker', label: 'connectors.brokerUrl', type: 'url', required: true,
      placeholder: 'mqtt://broker:1883  or  mqtts://broker:8883',
      hint: 'connectors.useMqttForPlainTcpPort1883OrMqtts',
    },
    { key: 'clientId', label: 'connectors.clientId', placeholder: 'dt-edge-ingest' },
    { key: 'username', label: 'connectors.username' },
    { key: 'password', label: 'connectors.password', type: 'password', sensitive: true },
  ],
  REST: [
    { key: 'baseUrl', label: 'connectors.baseUrl', type: 'url', required: true, placeholder: 'https://api.example.com' },
    { key: 'path', label: 'connectors.path', placeholder: '/ingest' },
    { key: 'method', label: 'connectors.method', placeholder: 'POST' },
    { key: 'authToken', label: 'connectors.authToken', type: 'password', sensitive: true },
  ],
  WEBSOCKET: [
    { key: 'url', label: 'connectors.webSocketUrl', type: 'url', required: true, placeholder: 'wss://stream.example.com/events' },
    { key: 'path', label: 'connectors.path', placeholder: '/socket' },
    { key: 'authToken', label: 'connectors.authToken', type: 'password', sensitive: true },
  ],
  UDP: [
    { key: 'host', label: 'connectors.host', required: true, placeholder: 'udp-gateway.internal' },
    { key: 'port', label: 'connectors.port', type: 'number', required: true, placeholder: '5140' },
  ],
  FILE: [
    {
      key: 'path', label: 'connectors.directory', required: true, placeholder: 'inbox',
      hint: 'connectors.directoryBelowTheFileConnectorBase',
    },
    ...inboxItemFields,
    { key: 'afterRead', label: 'connectors.afterRead', type: 'select', options: afterReadOptions, hint: 'connectors.moveFilesIntoProcessedDeleteThemOr' },
    { key: 'minAgeSeconds', label: 'connectors.minimumAgeS', type: 'number', placeholder: '10', hint: 'connectors.skipFilesModifiedLessThanThisAgoSo' },
  ],
  FTP: [
    { key: 'host', label: 'connectors.host', required: true, placeholder: 'ftp.example.com' },
    { key: 'port', label: 'connectors.port', type: 'number', placeholder: '21' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['explicit', 'implicit', 'none'], hint: 'connectors.ftpsVerifiesTheServerCertificateAgainst' },
    { key: 'username', label: 'connectors.username', required: true, placeholder: 'anonymous' },
    { key: 'password', label: 'connectors.password', type: 'password', sensitive: true },
    { key: 'path', label: 'connectors.remoteDirectory', required: true, placeholder: '/upload' },
    ...inboxItemFields,
    { key: 'afterRead', label: 'connectors.afterRead', type: 'select', options: afterReadOptions },
    { key: 'minAgeSeconds', label: 'connectors.minimumAgeS', type: 'number', placeholder: '10' },
  ],
  SFTP: [
    { key: 'host', label: 'connectors.host', required: true, placeholder: 'sftp.example.com' },
    { key: 'port', label: 'connectors.port', type: 'number', placeholder: '22' },
    { key: 'username', label: 'connectors.username', required: true },
    { key: 'password', label: 'connectors.password', type: 'password', sensitive: true },
    {
      key: 'privateKey', label: 'connectors.privateKey', type: 'textarea', sensitive: true,
      placeholder: '-----BEGIN OPENSSH PRIVATE KEY-----',
      hint: 'connectors.opensshOrPemKeyTextLeaveKeyAndPassword',
    },
    { key: 'passphrase', label: 'connectors.keyPassphrase', type: 'password', sensitive: true },
    {
      key: 'hostKeyFingerprint', label: 'connectors.hostKeyFingerprint', placeholder: 'SHA256:base64…',
      hint: 'connectors.requiredTheServerKeyIsTrustedOnly',
    },
    { key: 'path', label: 'connectors.remoteDirectory', required: true, placeholder: '/upload' },
    ...inboxItemFields,
    { key: 'afterRead', label: 'connectors.afterRead', type: 'select', options: afterReadOptions },
    { key: 'minAgeSeconds', label: 'connectors.minimumAgeS', type: 'number', placeholder: '10' },
  ],
  EMAIL: [
    { key: 'host', label: 'connectors.imapHost', required: true, placeholder: 'imap.example.com' },
    { key: 'port', label: 'connectors.port', type: 'number', placeholder: '993' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['implicit', 'starttls', 'none'], hint: 'connectors.implicitPort993StarttlsPort143' },
    { key: 'username', label: 'connectors.username', required: true },
    { key: 'password', label: 'connectors.password', type: 'password', sensitive: true },
    { key: 'folder', label: 'connectors.folder', placeholder: 'INBOX' },
    {
      key: 'content', label: 'connectors.read', type: 'select', options: ['attachments', 'body'],
      hint: 'connectors.attachmentsParsesEveryAttachmentFiltered',
    },
    { key: 'pattern', label: 'connectors.attachmentPattern', placeholder: '*.csv' },
    { key: 'afterRead', label: 'connectors.afterRead', type: 'select', options: ['seen', 'move', 'delete', 'keep'], hint: 'connectors.messagesAreReadWithPeekOnlyThisStep' },
  ],
  S3: [
    { key: 'endpoint', label: 'connectors.endpoint', type: 'url', placeholder: 'https://s3.example.com', hint: 'connectors.leaveEmptyForAwsAnyStorageWithThe' },
    { key: 'region', label: 'connectors.region', placeholder: 'us-east-1' },
    { key: 'bucket', label: 'connectors.bucket', required: true },
    { key: 'prefix', label: 'connectors.folder', placeholder: 'raw/readings', hint: 'connectors.objectsAreReadOrWrittenBelowThisPrefix' },
    ...s3KeyFields,
    { key: 'format', label: 'connectors.format', type: 'select', options: ['parquet', 'jsonl', 'csv'] },
    { key: 'timestampField', label: 'connectors.timestampField', only: 'OUTPUT', placeholder: 'time', hint: 'connectors.recordFieldStoredAsATimestampInParquet' },
    { key: 'partitionByDay', label: 'connectors.folderPerDay', type: 'select', options: ['true', 'false'], only: 'OUTPUT', hint: 'connectors.writesIntoDateYyyyMmDdFolders' },
    ...batchFields,
    { key: 'pattern', label: 'connectors.fileNamePattern', only: 'INPUT', placeholder: '*.parquet' },
    { key: 'afterRead', label: 'connectors.afterRead', type: 'select', options: ['keep', 'move', 'delete'], only: 'INPUT', hint: 'connectors.keepLeavesTheObjectItIsReadAgainOnly' },
    { key: 'minAgeSeconds', label: 'connectors.minimumAgeS', type: 'number', only: 'INPUT', placeholder: '10' },
  ],
  ICEBERG: [
    { key: 'catalogUri', label: 'connectors.catalogUrl', type: 'url', required: true, placeholder: 'https://catalog.example.com/api/catalog', hint: 'connectors.anIcebergRestCatalogEGPolarisLakekeeper' },
    { key: 'warehouse', label: 'connectors.warehouse', placeholder: 'analytics' },
    { key: 'table', label: 'connectors.table', required: true, placeholder: 'plant.readings' },
    { key: 'auth', label: 'connectors.catalogSignIn', type: 'select', options: ['none', 'oauth2', 'token', 'sigv4'], hint: 'connectors.oauth2UsesClientIdAndSecretTokenA' },
    { key: 'clientId', label: 'connectors.clientId' },
    { key: 'clientSecret', label: 'connectors.clientSecret', type: 'password', sensitive: true },
    { key: 'oauthServerUri', label: 'connectors.oauthTokenUrl', type: 'url' },
    { key: 'scope', label: 'connectors.oauthScope', placeholder: 'PRINCIPAL_ROLE:ALL' },
    { key: 'token', label: 'connectors.bearerToken', type: 'password', sensitive: true },
    { key: 's3Endpoint', label: 'connectors.storageEndpoint', type: 'url', placeholder: 'https://s3.example.com', hint: 'connectors.s3EndpointOfTheTableFilesLeaveEmpty' },
    { key: 'region', label: 'connectors.region', placeholder: 'us-east-1' },
    ...s3KeyFields.map((field) => ({ ...field, hint: field.key === 'accessKeyId' ? 'connectors.leaveEmptyWhenTheCatalogHandsOutStorage' : field.hint })),
    { key: 'tableMode', label: 'connectors.tableChanges', type: 'select', options: ['existing', 'manage'], only: 'OUTPUT', hint: 'connectors.existingNeverChangesTheTableAndRejects' },
    { key: 'timestampField', label: 'connectors.timestampField', only: 'OUTPUT', placeholder: 'time', hint: 'connectors.usedWhenTheTableIsCreatedStoredAs' },
    ...batchFields,
    { key: 'since', label: 'connectors.readFrom', only: 'INPUT', placeholder: '2026-01-01T00:00:00Z', hint: 'connectors.readsDataAppendedAfterThisTimeEmpty' },
  ],
  JDBC: [
    { key: 'engine', label: 'connectors.engine', type: 'select', required: true, options: ['trino', 'postgresql', 'databricks', 'snowflake', 'arrow-flight-sql'], hint: 'connectors.trinoAndPostgresqlWorkAtOnceForThe' },
    { key: 'host', label: 'connectors.host', required: true, placeholder: 'trino.example.com' },
    { key: 'port', label: 'connectors.port', type: 'number' },
    { key: 'database', label: 'connectors.database', placeholder: 'catalog/schema', hint: 'connectors.trinoCatalogSchema' },
    { key: 'table', label: 'connectors.table', required: true, placeholder: 'schema.readings', hint: 'connectors.theTableMustExist' },
    { key: 'tls', label: 'TLS', type: 'select', options: ['true', 'false'] },
    { key: 'username', label: 'connectors.username' },
    { key: 'password', label: 'connectors.passwordOrToken', type: 'password', sensitive: true },
    { key: 'httpPath', label: 'connectors.httpPathDatabricks' },
    { key: 'warehouse', label: 'connectors.warehouseSnowflake' },
    { key: 'cursorColumn', label: 'connectors.growingColumn', only: 'INPUT', required: true, placeholder: 'id', hint: 'connectors.aColumnThatOnlyGrowsEGASerial' },
    { key: 'startAt', label: 'connectors.startAfter', only: 'INPUT', hint: 'connectors.firstValueToSkipEmptyReadsTheTable' },
    { key: 'lagSeconds', label: 'connectors.waitForLateRowsS', type: 'number', only: 'INPUT', hint: 'connectors.onlyForATimestampColumnRowsYounger' },
    { key: 'batchColumn', label: 'connectors.batchColumn', only: 'OUTPUT', hint: 'connectors.optionalTextColumnForAWriteIdWithout' },
    ...batchFields,
  ],
  CUSTOM: [
    { key: 'handler', label: 'connectors.handlerId', placeholder: 'custom.transform.v1' },
    { key: 'endpoint', label: 'connectors.endpoint', placeholder: 'plugin://transformers/default' },
  ],
};

export const initialConfigByType = (type: ConnectorType, existing?: Record<string, unknown>) => {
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
export const sensitiveKeysOf = (type: ConnectorType) =>
  (connectorConfigSchema[type] || []).filter((field) => field.sensitive).map((field) => field.key);
