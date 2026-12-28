-- CON-09 to CON-11: endpoints and credentials owned by the installation, granted to tenants.
CREATE TABLE connections (
    id uuid PRIMARY KEY,
    name varchar(120) NOT NULL UNIQUE,
    connector_type varchar(255) NOT NULL,
    config text NOT NULL,
    description varchar(500),
    is_active boolean DEFAULT true NOT NULL,
    created_by uuid REFERENCES users(id) ON DELETE SET NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL
);

CREATE TABLE connection_grants (
    id uuid PRIMARY KEY,
    connection_id uuid NOT NULL REFERENCES connections(id) ON DELETE CASCADE,
    tenant_id uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    scope_prefix varchar(500),
    direction varchar(10) CHECK (direction IN ('INPUT', 'OUTPUT')),
    valid_from timestamp with time zone,
    valid_until timestamp with time zone,
    granted_by uuid REFERENCES users(id) ON DELETE SET NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    UNIQUE (connection_id, tenant_id),
    CHECK (valid_from IS NULL OR valid_until IS NULL OR valid_from < valid_until)
);
CREATE INDEX idx_connection_grants_tenant ON connection_grants(tenant_id);

CREATE TABLE connection_requests (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    connector_type varchar(255) NOT NULL,
    subject varchar(120) NOT NULL,
    details varchar(4000) NOT NULL,
    status varchar(20) NOT NULL CHECK (status IN ('OPEN', 'GRANTED', 'REJECTED', 'WITHDRAWN')),
    answer varchar(4000),
    connection_id uuid REFERENCES connections(id) ON DELETE SET NULL,
    requested_by uuid REFERENCES users(id) ON DELETE SET NULL,
    processed_by uuid REFERENCES users(id) ON DELETE SET NULL,
    created_at timestamp with time zone NOT NULL,
    processed_at timestamp with time zone
);
CREATE INDEX idx_connection_requests_tenant ON connection_requests(tenant_id, created_at);

-- A connection in use cannot be deleted.
ALTER TABLE connectors ADD COLUMN connection_id uuid REFERENCES connections(id);
CREATE INDEX idx_connectors_connection ON connectors(connection_id);
