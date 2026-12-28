-- Settings and state of the installation as a whole, one JSON document per name.
CREATE TABLE system_state (
    name varchar(100) PRIMARY KEY,
    document text NOT NULL,
    updated_at timestamp with time zone NOT NULL
);

-- These limits were stored with every tenant but never applied. Limits exist only where a system
-- administrator sets them; maxUsers and maxPipelines are enforced.
ALTER TABLE tenants ALTER COLUMN quota SET DEFAULT '{}';
UPDATE tenants SET quota = ((quota::jsonb) - 'max_users' - 'max_pipelines' - 'max_storage_mb')::text WHERE quota IS NOT NULL AND quota <> '';
