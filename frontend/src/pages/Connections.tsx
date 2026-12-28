import { useCallback, useEffect, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useAuthStore } from '../stores/auth';
import api from '../services/api';
import ConfigFields from '../components/ConfigFields';
import { connectorConfigSchema, initialConfigByType, type ConnectorType } from '../lib/connectorFields';
import { errorMessage } from '../lib/errorMessage';
import type { ConnectionGrant, ConnectionRequest, ExternalConnection, GrantedConnections, SaveConnectionGrant, Tenant } from '../types';

/** What the scope of a grant limits, per type. */
const scopeLabels: Partial<Record<ConnectorType, string>> = {
  MQTT: 'connections.scopeTopic', EMAIL: 'connections.scopeFolder', S3: 'connections.scopeFolder', ICEBERG: 'connections.scopeSchema', JDBC: 'connections.scopeSchema',
};
const scopeExamples: Partial<Record<ConnectorType, string>> = { MQTT: 'plant/heating', EMAIL: 'INBOX', S3: 'tenants/a', ICEBERG: 'plant', JDBC: 'plant' };
const statusColors: Record<ConnectionRequest['status'], string> = {
  OPEN: 'bg-amber-100 text-amber-800', GRANTED: 'bg-green-100 text-green-800', REJECTED: 'bg-red-100 text-red-800', WITHDRAWN: 'bg-gray-100 text-gray-700',
};
const statusLabels: Record<ConnectionRequest['status'], string> = {
  OPEN: 'connections.statusOpen', GRANTED: 'connections.statusGranted', REJECTED: 'connections.statusRejected', WITHDRAWN: 'connections.statusWithdrawn',
};
const day = (value?: string | null) => (value ? new Date(value).toLocaleDateString() : null);

/** Connections to external systems: system administrators own and grant them, tenants see and request them. */
export default function Connections() {
  const { t } = useTranslation();
  const { user, selectedTenantId, tenantContexts } = useAuthStore();
  const tenantId = selectedTenantId || user?.tenantId || tenantContexts[0]?.tenantId;
  const canRequest = Boolean(user?.superadmin || user?.abilities?.includes('*') || user?.abilities?.includes('tenant:manage'));
  /** Counts changes by the administration, which can concern this tenant too. */
  const [changes, setChanges] = useState(0);
  if (!canRequest) return <div className="card text-center py-12"><p className="text-gray-500">{t('connections.noPermission')}</p></div>;
  return (
    <div className="px-4 py-6 sm:px-0 space-y-8">
      <div>
        <h1 className="text-2xl font-bold text-gray-900">{t('connections.title')}</h1>
        <p className="mt-1 text-sm text-slate-600">{t('connections.intro')}</p>
      </div>
      {user?.superadmin && <Administration onChange={() => setChanges((n) => n + 1)} />}
      {tenantId && <TenantConnections key={`${tenantId}:${changes}`} tenantId={tenantId} />}
    </div>
  );
}

function ErrorBox({ text }: { text: string }) {
  return text ? <div role="alert" className="bg-red-50 border border-red-200 text-red-700 px-4 py-3 rounded-sm text-sm">{text}</div> : null;
}

function Dialog({ title, error, onSubmit, onClose, submitLabel, children }: {
  title: string; error: string; onSubmit: () => Promise<void>; onClose: () => void; submitLabel: string; children: ReactNode;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    try { await onSubmit(); } finally { setBusy(false); }
  };
  return (
    <div className="fixed inset-0 bg-black/50 flex items-center justify-center z-50 p-4">
      <form role="dialog" aria-modal="true" aria-label={title} onSubmit={submit} className="bg-white rounded-lg p-6 max-w-lg w-full max-h-[90vh] overflow-y-auto space-y-4">
        <h2 className="text-xl font-bold break-words">{title}</h2>
        <ErrorBox text={error} />
        {children}
        <div className="flex justify-end gap-2">
          <button type="button" className="btn-secondary" onClick={onClose}>{t('common.cancel')}</button>
          <button type="submit" className="btn-primary" disabled={busy}>{busy ? t('common.saving') : submitLabel}</button>
        </div>
      </form>
    </div>
  );
}

function GrantSummary({ grant }: { grant: Pick<ConnectionGrant, 'scopePrefix' | 'direction' | 'validFrom' | 'validUntil'> }) {
  const { t } = useTranslation();
  const from = day(grant.validFrom); const until = day(grant.validUntil);
  return <>{[
    grant.scopePrefix ? t('connections.onlyBelow', { scope: grant.scopePrefix }) : t('connections.unlimitedScope'),
    grant.direction && t(grant.direction === 'INPUT' ? 'connections.onlyRead' : 'connections.onlyWrite'),
    from && t('connections.from', { date: from }),
    until && t('connections.until', { date: until }),
  ].filter(Boolean).join(' · ')}</>;
}

// ── System administrators ─────────────────────────────────────────────────────

function Administration({ onChange }: { onChange: () => void }) {
  const { t } = useTranslation();
  const [connections, setConnections] = useState<ExternalConnection[]>([]);
  const [requests, setRequests] = useState<ConnectionRequest[]>([]);
  const [tenants, setTenants] = useState<Tenant[]>([]);
  const [types, setTypes] = useState<Record<string, string[]>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [editing, setEditing] = useState<ExternalConnection | 'new' | null>(null);
  const [granting, setGranting] = useState<{ connection: ExternalConnection; grant?: ConnectionGrant } | null>(null);
  const [answering, setAnswering] = useState<{ request: ConnectionRequest; action: 'grant' | 'reject' } | null>(null);

  const load = useCallback(async () => {
    const [c, r, ts, ty] = await Promise.all([api.getConnections(), api.getConnectionRequests({ status: 'OPEN' }), api.getTenantsRecursive(), api.getConnectionTypes()]);
    setConnections(c); setRequests(r); setTenants(ts); setTypes(ty);
  }, []);
  useEffect(() => {
    load().catch((err) => setError(errorMessage(err, t('common.loadingFailed')))).finally(() => setLoading(false));
  }, [load, t]);

  const run = async (action: () => Promise<unknown>) => {
    setError(''); setNotice('');
    try { await action(); await load(); onChange(); } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };
  const test = async (connection: ExternalConnection) => {
    setError(''); setNotice('');
    try {
      const result = await api.testConnection(connection.id);
      (result.ok ? setNotice : setError)(`${connection.name}: ${result.message}`);
    } catch (err) { setError(errorMessage(err, t('connections.testFailed'))); }
  };
  const saved = async () => { setEditing(null); setGranting(null); setAnswering(null); await load(); onChange(); };

  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h2 className="text-lg font-semibold">{t('connections.administration')}</h2>
        <button className="btn-primary text-sm" onClick={() => setEditing('new')}>{t('connections.create')}</button>
      </div>
      <ErrorBox text={error} />
      {notice && <div role="status" className="bg-green-50 border border-green-200 text-green-800 px-4 py-3 rounded-sm text-sm">{notice}</div>}

      {requests.length > 0 && (
        <div className="card space-y-3">
          <h3 className="font-semibold">{t('connections.openRequests', { count: requests.length })}</h3>
          {requests.map((request) => (
            <div key={request.id} className="border-t border-slate-200 pt-3 flex flex-wrap justify-between gap-3">
              <div className="min-w-0">
                <div><span className="font-medium">{request.subject}</span> <span className="text-xs text-slate-500">{request.connectorType} · {request.tenantName}{request.requestedBy ? ` · ${request.requestedBy}` : ''} · {day(request.createdAt)}</span></div>
                <p className="mt-1 text-sm text-slate-600 whitespace-pre-wrap break-words">{request.details}</p>
              </div>
              <div className="flex items-start gap-3 text-sm">
                <button className="text-primary-600" onClick={() => setAnswering({ request, action: 'grant' })}>{t('connections.grant')}</button>
                <button className="text-red-600" onClick={() => setAnswering({ request, action: 'reject' })}>{t('connections.reject')}</button>
              </div>
            </div>
          ))}
        </div>
      )}

      {loading ? <div className="card animate-pulse"><div className="h-4 bg-gray-200 rounded-sm w-1/3" /></div>
        : connections.length === 0 ? <div className="card text-center py-8 text-slate-500">{t('connections.none')}</div>
          : connections.map((connection) => (
            <div key={connection.id} className="card p-4!">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-semibold">{connection.name}</span>
                    <span className="text-xs text-slate-500">{connection.connectorType}</span>
                    {!connection.isActive && <span className="px-2 py-0.5 text-xs rounded-sm bg-gray-100 text-gray-700">{t('connections.switchedOff')}</span>}
                    <span className="text-xs text-slate-500">{t('connections.usedBy', { count: connection.connectorCount })}</span>
                  </div>
                  {connection.description && <p className="mt-1 text-sm text-slate-600">{connection.description}</p>}
                </div>
                <div className="flex flex-wrap gap-3 text-sm">
                  <button className="text-emerald-700" onClick={() => test(connection)}>{t('connections.test')}</button>
                  <button className="text-primary-600" onClick={() => setEditing(connection)}>{t('common.edit')}</button>
                  <button className="text-primary-600" onClick={() => run(() => api.saveConnection(connection.id, { isActive: !connection.isActive }))}>
                    {t(connection.isActive ? 'connections.switchOff' : 'connections.switchOn')}
                  </button>
                  <button className="text-red-600 disabled:opacity-40" disabled={connection.connectorCount > 0} title={connection.connectorCount > 0 ? t('connections.stillUsed') : undefined}
                    onClick={() => window.confirm(t('connections.deleteConfirm', { name: connection.name })) && run(() => api.deleteConnection(connection.id))}>{t('common.delete')}</button>
                </div>
              </div>
              <ul className="mt-3 space-y-1 text-sm">
                {connection.grants.map((grant) => (
                  <li key={grant.tenantId} className="flex flex-wrap justify-between gap-2 border-t border-slate-100 pt-1">
                    <span><span className="font-medium">{grant.tenantName}</span> <span className="text-slate-600"><GrantSummary grant={grant} /></span>
                      {!grant.isValid && <span className="ml-2 px-2 py-0.5 text-xs rounded-sm bg-amber-100 text-amber-800">{t('connections.notValidNow')}</span>}</span>
                    <span className="flex gap-3">
                      <button className="text-primary-600" onClick={() => setGranting({ connection, grant })}>{t('common.edit')}</button>
                      <button className="text-red-600" onClick={() => window.confirm(t('connections.revokeConfirm', { name: connection.name, tenant: grant.tenantName })) && run(() => api.revokeConnection(connection.id, grant.tenantId))}>{t('connections.revoke')}</button>
                    </span>
                  </li>
                ))}
              </ul>
              <button className="mt-2 text-sm text-primary-600" onClick={() => setGranting({ connection })}>{t('connections.grantToTenant')}</button>
            </div>
          ))}

      {editing && <ConnectionDialog connection={editing === 'new' ? null : editing} types={types} onClose={() => setEditing(null)} onSaved={saved} />}
      {granting && <GrantDialog {...granting} tenants={tenants.filter((tenant) => !granting.connection.grants.some((g) => g.tenantId === tenant.id))} onClose={() => setGranting(null)} onSaved={saved} />}
      {answering && <AnswerDialog {...answering} connections={connections.filter((c) => c.connectorType === answering.request.connectorType)} onClose={() => setAnswering(null)} onSaved={saved} />}
    </section>
  );
}

function ConnectionDialog({ connection, types, onClose, onSaved }: {
  connection: ExternalConnection | null; types: Record<string, string[]>; onClose: () => void; onSaved: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const [type, setType] = useState<ConnectorType>(connection?.connectorType ?? 'MQTT');
  const [name, setName] = useState(connection?.name ?? '');
  const [description, setDescription] = useState(connection?.description ?? '');
  const [config, setConfig] = useState(initialConfigByType(type, connection?.config));
  const [removed, setRemoved] = useState<string[]>([]);
  const [error, setError] = useState('');
  const fields = connectorConfigSchema[type].filter((field) => !types[type]?.includes(field.key));

  const submit = async () => {
    // Settings the form does not show stay as they are.
    const shown = Object.fromEntries(fields.map((field) => [field.key, removed.includes(field.key) ? null : config[field.key]?.trim() ?? '']));
    try {
      await api.saveConnection(connection?.id ?? null, { name: name.trim(), description: description.trim(), connectorType: type, config: { ...connection?.config, ...shown } });
      await onSaved();
    } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };

  return (
    <Dialog title={connection ? t('connections.editTitle', { name: connection.name }) : t('connections.create')} error={error} onSubmit={submit} onClose={onClose} submitLabel={t('common.save')}>
      <label className="block text-sm">{t('common.name')}
        <input className="input mt-1" required maxLength={120} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="block text-sm">{t('common.type')}
        <select className="input mt-1" value={type} disabled={Boolean(connection)} onChange={(e) => { const next = e.target.value as ConnectorType; setType(next); setConfig(initialConfigByType(next)); }}>
          {Object.keys(types).map((key) => <option key={key} value={key}>{key}</option>)}
        </select>
      </label>
      <label className="block text-sm">{t('connections.descriptionForTenants')}
        <input className="input mt-1" maxLength={500} value={description} onChange={(e) => setDescription(e.target.value)} />
      </label>
      <ConfigFields fields={fields} values={config} onChange={(key, value) => setConfig((prev) => ({ ...prev, [key]: value }))}
        isStored={(key) => Boolean(connection?.storedSecrets.includes(key)) && !removed.includes(key)} idPrefix="connection" enforceRequired={!connection} />
      {connection?.storedSecrets.filter((key) => !removed.includes(key)).map((key) => (
        <button key={key} type="button" className="block text-sm text-red-600" onClick={() => setRemoved((prev) => [...prev, key])}>{t('connections.removeSecret', { field: key })}</button>
      ))}
    </Dialog>
  );
}

function GrantFields({ type, value, onChange }: { type: ConnectorType; value: SaveConnectionGrant; onChange: (value: SaveConnectionGrant) => void }) {
  const { t } = useTranslation();
  /** Shown and entered as local days; the last day counts completely. */
  const toDay = (iso?: string | null) => (iso ? new Date(new Date(iso).getTime() - new Date(iso).getTimezoneOffset() * 60_000).toISOString().slice(0, 10) : '');
  return <>
    <label className="block text-sm">{t(scopeLabels[type] ?? 'connections.scopePath')}
      <input className="input mt-1" value={value.scopePrefix ?? ''} placeholder={scopeExamples[type] ?? 'v1/meters'} onChange={(e) => onChange({ ...value, scopePrefix: e.target.value })} />
      <span className="block mt-1 text-xs text-slate-500">{t('connections.scopeHint')}</span>
    </label>
    <label className="block text-sm">{t('connectors.direction')}
      <select className="input mt-1" value={value.direction ?? ''} onChange={(e) => onChange({ ...value, direction: (e.target.value || null) as SaveConnectionGrant['direction'] })}>
        <option value="">{t('connections.bothDirections')}</option>
        <option value="INPUT">{t('connections.onlyRead')}</option>
        <option value="OUTPUT">{t('connections.onlyWrite')}</option>
      </select>
    </label>
    <div className="grid grid-cols-2 gap-3">
      <label className="block text-sm">{t('connections.validFrom')}
        <input type="date" className="input mt-1" value={toDay(value.validFrom)} onChange={(e) => onChange({ ...value, validFrom: e.target.value ? new Date(`${e.target.value}T00:00:00`).toISOString() : null })} />
      </label>
      <label className="block text-sm">{t('connections.validUntil')}
        <input type="date" className="input mt-1" value={toDay(value.validUntil)} onChange={(e) => onChange({ ...value, validUntil: e.target.value ? new Date(`${e.target.value}T23:59:59`).toISOString() : null })} />
      </label>
    </div>
  </>;
}

function GrantDialog({ connection, grant, tenants, onClose, onSaved }: {
  connection: ExternalConnection; grant?: ConnectionGrant; tenants: Tenant[]; onClose: () => void; onSaved: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const [tenantId, setTenantId] = useState(grant?.tenantId ?? '');
  const [value, setValue] = useState<SaveConnectionGrant>({ scopePrefix: grant?.scopePrefix, direction: grant?.direction, validFrom: grant?.validFrom, validUntil: grant?.validUntil });
  const [error, setError] = useState('');
  const submit = async () => {
    try { await api.grantConnection(connection.id, tenantId, value); await onSaved(); } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };
  return (
    <Dialog title={t('connections.grantTitle', { name: connection.name })} error={error} onSubmit={submit} onClose={onClose} submitLabel={t('connections.grant')}>
      <label className="block text-sm">{t('nav.tenant')}
        <select className="input mt-1" required disabled={Boolean(grant)} value={tenantId} onChange={(e) => setTenantId(e.target.value)}>
          {grant ? <option value={grant.tenantId}>{grant.tenantName}</option> : <option value="">{t('connections.chooseTenant')}</option>}
          {tenants.map((tenant) => <option key={tenant.id} value={tenant.id}>{tenant.name}</option>)}
        </select>
      </label>
      <GrantFields type={connection.connectorType} value={value} onChange={setValue} />
    </Dialog>
  );
}

function AnswerDialog({ request, action, connections, onClose, onSaved }: {
  request: ConnectionRequest; action: 'grant' | 'reject'; connections: ExternalConnection[]; onClose: () => void; onSaved: () => Promise<void>;
}) {
  const { t } = useTranslation();
  const [connectionId, setConnectionId] = useState('');
  const [value, setValue] = useState<SaveConnectionGrant>({});
  const [answer, setAnswer] = useState('');
  const [error, setError] = useState('');
  const submit = async () => {
    try {
      await api.answerConnectionRequest(request.id, action, action === 'grant' ? { ...value, connectionId, answer } : { answer });
      await onSaved();
    } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };
  return (
    <Dialog title={request.subject} error={error} onSubmit={submit} onClose={onClose} submitLabel={t(action === 'grant' ? 'connections.grant' : 'connections.reject')}>
      <p className="text-sm text-slate-600 whitespace-pre-wrap break-words">{request.tenantName}: {request.details}</p>
      {action === 'grant' && <>
        <label className="block text-sm">{t('connectors.connection')}
          <select className="input mt-1" required value={connectionId} onChange={(e) => setConnectionId(e.target.value)}>
            <option value="">{t(connections.length ? 'connectors.chooseConnection' : 'connections.createFirst', { type: request.connectorType })}</option>
            {connections.map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}
          </select>
        </label>
        <GrantFields type={request.connectorType} value={value} onChange={setValue} />
      </>}
      <label className="block text-sm">{t(action === 'grant' ? 'connections.answerOptional' : 'connections.answerReason')}
        <textarea className="input mt-1" rows={3} maxLength={4000} required={action === 'reject'} value={answer} onChange={(e) => setAnswer(e.target.value)} />
      </label>
    </Dialog>
  );
}

// ── Tenants ───────────────────────────────────────────────────────────────────

function TenantConnections({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const [granted, setGranted] = useState<GrantedConnections['items']>([]);
  const [requests, setRequests] = useState<ConnectionRequest[]>([]);
  const [asking, setAsking] = useState(false);
  const [error, setError] = useState('');
  const load = useCallback(async () => {
    const [g, r] = await Promise.all([api.getGrantedConnections(tenantId), api.getConnectionRequests({ tenantId })]);
    setGranted(g.items); setRequests(r); setError('');
  }, [tenantId]);
  useEffect(() => { load().catch((err) => setError(errorMessage(err, t('common.loadingFailed')))); }, [load, t]);

  const withdraw = async (request: ConnectionRequest) => {
    try { await api.answerConnectionRequest(request.id, 'withdraw'); await load(); } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };

  return (
    <section className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h2 className="text-lg font-semibold">{t('connections.ofThisTenant')}</h2>
        <button className="btn-secondary text-sm" onClick={() => setAsking(true)}>{t('connections.request')}</button>
      </div>
      <ErrorBox text={error} />
      <div className="card">
        {granted.length === 0 ? <p className="text-sm text-slate-500">{t('connections.nothingGranted')}</p> : (
          <ul className="space-y-2 text-sm">
            {granted.map((item) => (
              <li key={item.id}>
                <span className="font-medium">{item.name}</span> <span className="text-xs text-slate-500">{item.connectorType}</span>
                {!item.isUsable && <span className="ml-2 px-2 py-0.5 text-xs rounded-sm bg-amber-100 text-amber-800">{t('connections.notUsableNow')}</span>}
                <div className="text-slate-600"><GrantSummary grant={item} />{item.description ? ` · ${item.description}` : ''}</div>
              </li>
            ))}
          </ul>
        )}
      </div>
      {requests.length > 0 && (
        <div className="card">
          <h3 className="font-semibold mb-2">{t('connections.requests')}</h3>
          <ul className="space-y-3 text-sm">
            {requests.map((request) => (
              <li key={request.id} className="flex flex-wrap justify-between gap-2">
                <div className="min-w-0">
                  <span className="font-medium">{request.subject}</span> <span className="text-xs text-slate-500">{request.connectorType} · {day(request.createdAt)}</span>
                  <span className={`ml-2 px-2 py-0.5 text-xs rounded-sm ${statusColors[request.status]}`}>{t(statusLabels[request.status])}</span>
                  {request.answer && <p className="mt-1 text-slate-600 whitespace-pre-wrap break-words">{request.answer}</p>}
                </div>
                {request.status === 'OPEN' && <button className="text-red-600" onClick={() => withdraw(request)}>{t('connections.withdraw')}</button>}
              </li>
            ))}
          </ul>
        </div>
      )}
      {asking && <RequestDialog tenantId={tenantId} onClose={() => setAsking(false)} onSaved={async () => { setAsking(false); await load(); }} />}
    </section>
  );
}

function RequestDialog({ tenantId, onClose, onSaved }: { tenantId: string; onClose: () => void; onSaved: () => Promise<void> }) {
  const { t } = useTranslation();
  const [form, setForm] = useState({ connectorType: 'REST' as ConnectorType, subject: '', details: '' });
  const [error, setError] = useState('');
  const submit = async () => {
    try { await api.requestConnection(tenantId, form); await onSaved(); } catch (err) { setError(errorMessage(err, t('common.saveFailed'))); }
  };
  return (
    <Dialog title={t('connections.request')} error={error} onSubmit={submit} onClose={onClose} submitLabel={t('connections.sendRequest')}>
      <label className="block text-sm">{t('common.type')}
        <select className="input mt-1" value={form.connectorType} onChange={(e) => setForm({ ...form, connectorType: e.target.value as ConnectorType })}>
          {Object.keys(connectorConfigSchema).filter((type) => !['UDP', 'FILE', 'CUSTOM'].includes(type)).map((type) => <option key={type} value={type}>{type}</option>)}
        </select>
      </label>
      <label className="block text-sm">{t('connections.requestSubject')}
        <input className="input mt-1" required maxLength={120} value={form.subject} onChange={(e) => setForm({ ...form, subject: e.target.value })} />
      </label>
      <label className="block text-sm">{t('connections.requestDetails')}
        <textarea className="input mt-1" rows={5} required maxLength={4000} value={form.details} onChange={(e) => setForm({ ...form, details: e.target.value })} />
        <span className="block mt-1 text-xs text-slate-500">{t('connections.requestHint')}</span>
      </label>
    </Dialog>
  );
}
