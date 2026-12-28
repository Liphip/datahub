/** The permissions the product defines (backend: `dto/PermissionDto.kt`), grouped for selection. */
export const PERMISSION_GROUPS = [
  {
    label: 'Pipeline',
    abilities: ['pipeline:read', 'pipeline:write', 'pipeline:execute'],
  },
  {
    label: 'Module',
    abilities: ['module:read', 'module:write', 'module:delete'],
  },
  {
    label: 'Connector',
    abilities: ['connector:read', 'connector:write', 'connector:delete'],
  },
  {
    label: 'Secrets',
    abilities: ['secret:manage'],
  },
  {
    label: 'Data',
    abilities: ['data:read', 'data:write', 'data:export'],
  },
  {
    label: 'Metadata',
    abilities: ['metadata:read', 'metadata:write'],
  },
  {
    label: 'Alerts',
    abilities: ['alert:read', 'alert:configure'],
  },
  {
    label: 'Users / Tenant',
    abilities: ['user:read', 'user:write', 'user:delete', 'tenant:manage'],
  },
  {
    label: 'Audit',
    abilities: ['audit:read', 'audit.note:write'],
  },
];
