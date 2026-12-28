-- Connectors to third-party lakehouses: S3-compatible object storage, Iceberg REST catalogs, SQL over JDBC.
ALTER TABLE connectors DROP CONSTRAINT connectors_connector_type_check;
ALTER TABLE connectors ADD CONSTRAINT connectors_connector_type_check
    CHECK (connector_type IN ('MQTT', 'REST', 'WEBSOCKET', 'UDP', 'FILE', 'FTP', 'SFTP', 'EMAIL', 'S3', 'ICEBERG', 'JDBC', 'CUSTOM'));

CREATE TABLE connector_delivery_batches (
    id uuid PRIMARY KEY,
    connector_id uuid NOT NULL REFERENCES connectors (id) ON DELETE CASCADE,
    open_key uuid UNIQUE,
    records integer NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    next_attempt_at timestamptz DEFAULT now() NOT NULL,
    claimed_until timestamptz,
    last_error text,
    created_at timestamptz DEFAULT now() NOT NULL,
    finished_at timestamptz
);
CREATE INDEX idx_delivery_batches_connector ON connector_delivery_batches (connector_id, created_at DESC);

CREATE TABLE connector_deliveries (
    id uuid PRIMARY KEY,
    connector_id uuid NOT NULL REFERENCES connectors (id) ON DELETE CASCADE,
    delivery_key varchar(300) NOT NULL,
    status varchar(20) DEFAULT 'BUFFERED' NOT NULL,
    payload text,
    records integer NOT NULL,
    batch_id uuid REFERENCES connector_delivery_batches (id) ON DELETE SET NULL,
    error text,
    created_at timestamptz DEFAULT now() NOT NULL,
    updated_at timestamptz DEFAULT now() NOT NULL,
    CONSTRAINT connector_deliveries_key UNIQUE (connector_id, delivery_key),
    CONSTRAINT connector_deliveries_status_check CHECK (status IN ('BUFFERED', 'DELIVERED', 'FAILED'))
);
CREATE INDEX idx_deliveries_buffered ON connector_deliveries (connector_id, created_at) WHERE status = 'BUFFERED';
CREATE INDEX idx_deliveries_batch ON connector_deliveries (batch_id) WHERE batch_id IS NOT NULL;
CREATE INDEX idx_deliveries_updated ON connector_deliveries (updated_at) WHERE status = 'DELIVERED';

CREATE TABLE connector_cursors (
    connector_id uuid PRIMARY KEY REFERENCES connectors (id) ON DELETE CASCADE,
    position text,
    pending text,
    updated_at timestamptz DEFAULT now() NOT NULL
);
