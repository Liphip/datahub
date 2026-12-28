-- The audit trail outlives what it is about (AUD-05). With these references a tenant or an account could
-- never be deleted once anything about it was recorded, because records cannot be changed either.
ALTER TABLE audit_events DROP CONSTRAINT audit_events_tenant_id_fkey;
ALTER TABLE audit_events DROP CONSTRAINT audit_events_actor_id_fkey;
ALTER TABLE audit_notes DROP CONSTRAINT audit_notes_tenant_id_fkey;
ALTER TABLE audit_notes DROP CONSTRAINT audit_notes_author_id_fkey;

ALTER TABLE connector_revisions DROP CONSTRAINT connector_revisions_created_by_fkey;
ALTER TABLE connector_revisions ADD CONSTRAINT connector_revisions_created_by_fkey FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE SET NULL;
ALTER TABLE executions DROP CONSTRAINT executions_module_version_id_fkey;
ALTER TABLE executions ADD CONSTRAINT executions_module_version_id_fkey FOREIGN KEY (module_version_id) REFERENCES module_versions(id) ON DELETE CASCADE;
