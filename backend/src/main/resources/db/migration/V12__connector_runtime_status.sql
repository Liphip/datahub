-- What the ingest service that runs a connector reports about it, for the services that only show it.
CREATE TABLE connector_runtime_status (
    connector_id uuid PRIMARY KEY REFERENCES connectors(id) ON DELETE CASCADE,
    checks text NOT NULL,
    updated_at timestamp with time zone NOT NULL
);
